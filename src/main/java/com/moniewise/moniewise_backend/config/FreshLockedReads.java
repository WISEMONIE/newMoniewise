package com.moniewise.moniewise_backend.config;

import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactoryBean;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.stereotype.Component;

import javax.persistence.EntityManager;
import javax.persistence.EntityManagerFactory;
import javax.persistence.LockModeType;
import java.util.Optional;

/**
 * Makes every repository method marked {@code @Lock(PESSIMISTIC_WRITE)} return what is in the
 * database once the lock is held.
 *
 * <p>Hibernate keeps one copy of each record per transaction. If the record was already read
 * (loading a user also loads the wallet), a locked read waits for the lock and then hands back
 * the copy from before the wait. Two sends at the same moment both saw the full balance, so the
 * same money could be spent twice. Unsaved changes are written first, then the record is re-read.
 */
@Component
public class FreshLockedReads implements BeanPostProcessor {

    private final ObjectProvider<EntityManagerFactory> entityManagerFactory;

    public FreshLockedReads(ObjectProvider<EntityManagerFactory> entityManagerFactory) {
        this.entityManagerFactory = entityManagerFactory;
    }

    @Override
    public Object postProcessBeforeInitialization(Object bean, String beanName) {
        if (bean instanceof JpaRepositoryFactoryBean) {
            MethodInterceptor reread = call -> {
                Lock lock = AnnotatedElementUtils.findMergedAnnotation(call.getMethod(), Lock.class);
                Object found = call.proceed();
                if (lock != null && lock.value() == LockModeType.PESSIMISTIC_WRITE) {
                    reread(found);
                }
                return found;
            };
            ((JpaRepositoryFactoryBean<?, ?, ?>) bean).addRepositoryFactoryCustomizer(factory ->
                    factory.addRepositoryProxyPostProcessor((proxy, info) -> proxy.addAdvice(reread)));
        }
        return bean;
    }

    private void reread(Object found) {
        EntityManager em = EntityManagerFactoryUtils.getTransactionalEntityManager(entityManagerFactory.getObject());
        if (em == null || found == null) {
            return;
        }
        Object value = found instanceof Optional ? ((Optional<?>) found).orElse(null) : found;
        Iterable<?> records = value instanceof Iterable ? (Iterable<?>) value
                : value == null ? java.util.List.of() : java.util.List.of(value);
        em.flush();
        for (Object record : records) {
            if (em.contains(record)) {
                em.refresh(record);
            }
        }
    }
}
