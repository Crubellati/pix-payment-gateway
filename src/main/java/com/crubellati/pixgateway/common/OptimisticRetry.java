package com.crubellati.pixgateway.common;

import jakarta.persistence.OptimisticLockException;
import org.hibernate.StaleObjectStateException;
import org.hibernate.StaleStateException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.Supplier;

/**
 * Runs a transactional unit of work and retries it when an optimistic lock conflict
 * happens (JPA @Version). This turns "lost update" scenarios into a retry + re-read,
 * where business rules (e.g. balance check) are evaluated against fresh state.
 */
@Component
public class OptimisticRetry {

    private static final int MAX_ATTEMPTS = 8;

    private final TransactionTemplate transactionTemplate;

    public OptimisticRetry(TransactionTemplate transactionTemplate) {
        this.transactionTemplate = transactionTemplate;
    }

    public <T> T execute(Supplier<T> action) {
        for (int attempt = 1; ; attempt++) {
            try {
                return transactionTemplate.execute(status -> action.get());
            } catch (RuntimeException ex) {
                if (!isOptimisticFailure(ex) || attempt >= MAX_ATTEMPTS) {
                    throw ex;
                }
                try {
                    Thread.sleep(10L * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw ex;
                }
            }
        }
    }

    public static boolean isOptimisticFailure(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof OptimisticLockingFailureException
                    || current instanceof OptimisticLockException
                    || current instanceof StaleObjectStateException
                    || current instanceof StaleStateException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
