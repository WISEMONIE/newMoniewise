package com.moniewise.moniewise_backend.service;

import com.moniewise.moniewise_backend.entity.SystemConfig;
import com.moniewise.moniewise_backend.repository.SystemConfigRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SystemConfigServiceTest {

    private final SystemConfigRepository repository = mock(SystemConfigRepository.class);
    private final SystemConfigService service = new SystemConfigService(repository);

    @BeforeEach
    void oneSetting() {
        inDatabase("10");
    }

    @AfterEach
    void endTransaction() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private static SystemConfig row(String value) {
        SystemConfig c = new SystemConfig();
        c.setConfigKey("fee");
        c.setConfigValue(value);
        return c;
    }

    private void inDatabase(String value) {
        when(repository.findAll()).thenReturn(List.of(row(value)));
        when(repository.findByConfigKey("fee")).thenReturn(Optional.of(row(value)));
    }

    @Test
    void manySettingsCostOneRead() {
        assertEquals(10, service.getInt("fee", 0));
        assertEquals("none", service.getString("missing", "none"));
        assertTrue(service.getBoolean("also.missing", true));
        verify(repository, times(1)).findAll();
    }

    @Test
    void aChangeIsSeenAtOnce() {
        assertEquals("10", service.getString("fee"));
        inDatabase("20");
        service.set("fee", "20", null);
        assertEquals("20", service.getString("fee"));
    }

    @Test
    void aReadBeforeTheCommitDoesNotKeepTheOldValue() {
        TransactionSynchronizationManager.initSynchronization();
        service.set("fee", "20", null);
        assertEquals("10", service.getString("fee")); // another request, before the commit
        inDatabase("20");
        TransactionSynchronizationManager.getSynchronizations()
                .forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_COMMITTED));
        assertEquals("20", service.getString("fee"));
    }

    @Test
    void aChangeMadeWhileReadingIsNotMissed() {
        when(repository.findAll()).thenAnswer(call -> {
            service.evictCache("fee"); // the change lands while this read is running
            return List.of(row("10"));
        }).thenReturn(List.of(row("20")));
        service.getString("fee");
        assertEquals("20", service.getString("fee"));
    }

    @Test
    void aFailedReadIsNotRemembered() {
        when(repository.findAll()).thenThrow(new IllegalStateException("database down"))
                .thenReturn(List.of(row("10")));
        service.warmCache();
        assertEquals("10", service.getString("fee"));
        verify(repository, times(0)).save(any());
    }
}
