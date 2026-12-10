package com.ee2be.nethernet;

import io.github.sendablemetatype.netty.channel.nethernet.signaling.NetherNetXboxRpcSignaling;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;

/**
 * Thread-safe {@link NetherNetXboxRpcSignaling.TokenSupplier} backed by {@link PlayFabTokenManager}.
 */
public final class XboxSignalingTokens implements NetherNetXboxRpcSignaling.TokenSupplier, AutoCloseable {

    private final PlayFabTokenManager tokenManager;
    private final ExecutorService executor;

    private CompletableFuture<String> latest;
    private CompletableFuture<String> requested;

    public XboxSignalingTokens(PlayFabTokenManager tokenManager) {
        this.tokenManager = tokenManager;
        this.executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "NetherNet-Token");
            t.setDaemon(true);
            return t;
        });
    }

    @Override
    public synchronized CompletionStage<String> token(boolean refresh) {
        CompletableFuture<String> current = latest;
        if (refresh) {
            String refused = (requested != null && requested.state() == Future.State.SUCCESS)
                    ? requested.resultNow()
                    : null;
            current = submit(() -> {
                if (refused == null || refused.equals(tokenManager.getMCToken())) {
                    tokenManager.invalidate();
                }
                return tokenManager.authenticate();
            });
        } else if (current == null || current.isDone()) {
            current = submit(tokenManager::authenticate);
        }
        requested = current;
        return current.minimalCompletionStage();
    }

    private CompletableFuture<String> submit(Supplier<String> supplier) {
        CompletableFuture<String> future = new CompletableFuture<>();
        try {
            executor.execute(() -> {
                try {
                    String token = supplier.get();
                    if (token != null) {
                        future.complete(token);
                    } else {
                        future.completeExceptionally(new IOException("Could not acquire PlayFab MCToken"));
                    }
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            });
        } catch (RejectedExecutionException e) {
            future.completeExceptionally(e);
        }
        latest = future;
        return future;
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
