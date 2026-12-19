package com.moniewise.moniewise_backend.exception;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.moniewise.moniewise_backend.config.SentryConfig;
import io.sentry.Hint;
import io.sentry.SentryEvent;
import org.apache.catalina.connector.ClientAbortException;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Someone closes the app or loses their network before our answer reaches them. That is not our fault. */
class PhoneHungUpTest {

    static final CountDownLatch asked = new CountDownLatch(1);
    static final CountDownLatch hungUp = new CountDownLatch(1);
    static final BlockingQueue<Exception> seen = new LinkedBlockingQueue<>();

    @Test
    void aRealDroppedConnectionIsNotAnError() throws Exception {
        List<ILoggingEvent> errors = new CopyOnWriteArrayList<>();
        AppenderBase<ILoggingEvent> ear = new AppenderBase<>() {
            @Override
            protected void append(ILoggingEvent event) {
                if (event.getLevel().isGreaterOrEqual(Level.ERROR)) {
                    errors.add(event);
                }
            }
        };
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ear.start();
        root.addAppender(ear);
        var server = new AnnotationConfigServletWebServerApplicationContext(Server.class);
        try {
            Socket phone = new Socket("localhost", server.getWebServer().getPort());
            phone.getOutputStream().write("GET /banks HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            assertTrue(asked.await(20, TimeUnit.SECONDS), "the server got the request");
            phone.setSoLinger(true, 0);
            phone.close();
            hungUp.countDown();

            Exception what = seen.poll(20, TimeUnit.SECONDS);
            assertNotNull(what, "the server noticed");
            assertNull(sentry(what), "no alarm for " + what);
        } finally {
            server.close(); // waits for the request to end
            root.detachAppender(ear);
        }
        assertEquals(List.of(), errors.stream().map(ILoggingEvent::getFormattedMessage).toList());
    }

    /** The same words about the bank's line are ours to know about. */
    @Test
    void aLineToTheBankThatDropsIsStillReported() {
        assertNotNull(sentry(new IOException("Broken pipe")));
        assertNotNull(sentry(new RuntimeException("Rubies", new IOException("Connection reset by peer"))));
        assertNull(sentry(new RuntimeException(new ClientAbortException(new IOException("Broken pipe")))));
        assertEquals(500, new GlobalExceptionHandler().handleGeneric(new IOException("Broken pipe"),
                new org.springframework.web.context.request.ServletWebRequest(
                        new org.springframework.mock.web.MockHttpServletRequest())).getStatusCodeValue());
    }

    private static SentryEvent sentry(Throwable t) {
        return new SentryConfig().transientDatabaseDisconnectFilter().execute(new SentryEvent(t), new Hint());
    }

    @RestController
    static class Banks {
        @GetMapping("/banks")
        Object banks() throws InterruptedException {
            asked.countDown();
            hungUp.await(20, TimeUnit.SECONDS);
            return Collections.nCopies(200_000, Map.of("name", "A bank with a long enough name"));
        }
    }

    @Configuration
    @EnableWebMvc
    static class Server implements WebMvcConfigurer {
        @Bean TomcatServletWebServerFactory tomcat() { return new TomcatServletWebServerFactory(0); }
        @Bean DispatcherServlet dispatcher(WebApplicationContext context) { return new DispatcherServlet(context); }
        @Bean ServletRegistrationBean<DispatcherServlet> at(DispatcherServlet d) { return new ServletRegistrationBean<>(d, "/"); }
        @Bean Banks banks() { return new Banks(); }
        @Bean GlobalExceptionHandler handler() { return new GlobalExceptionHandler(); }

        /** Sees the fault first, as Sentry does, and leaves it to the others. */
        @Override
        public void extendHandlerExceptionResolvers(List<HandlerExceptionResolver> resolvers) {
            resolvers.add(0, (request, response, handler, ex) -> {
                seen.add(ex);
                return (ModelAndView) null;
            });
        }
    }
}
