package com.datasophon.api.master.recovery;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

public final class CommandTransactions {
    private final TransactionTemplate transaction;

    public CommandTransactions(PlatformTransactionManager manager) {
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    // A rollback-only transaction can return normally. Publish no result until the independent commit is confirmed.
    public <T> T committed(Supplier<T> work) {
        var confirmed = new AtomicBoolean();
        T result = transaction.execute(tx -> {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    confirmed.set(true);
                }
            });
            return work.get();
        });
        if (!confirmed.get()) {
            throw new IllegalStateException("Command transaction was not committed");
        }
        return result;
    }

}
