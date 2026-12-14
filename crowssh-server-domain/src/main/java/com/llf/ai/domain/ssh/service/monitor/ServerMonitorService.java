package com.llf.ai.domain.ssh.service.monitor;

import com.llf.ai.domain.ssh.adapter.port.IServerMonitorPort;
import com.llf.ai.domain.ssh.adapter.port.ISshSessionPort;
import com.llf.ai.domain.ssh.adapter.port.ServerMonitorUnavailableException;
import com.llf.ai.domain.ssh.model.entity.ServerMonitorSnapshotEntity;
import com.llf.ai.domain.ssh.model.valobj.SshConnectionInvalidatedEvent;
import com.llf.ai.domain.ssh.service.IServerMonitorService;
import com.llf.ai.domain.ssh.service.ISshConnectionOwnershipService;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 服务器监控领域服务。
 */
@Service
public class ServerMonitorService implements IServerMonitorService {

    private static final long SNAPSHOT_CACHE_TTL_MS = 1_500L;

    private record CachedSnapshot(ServerMonitorSnapshotEntity snapshot, long expiresAtMs) {
    }

    private final ISshSessionPort sshSessionPort;
    private final IServerMonitorPort serverMonitorPort;
    private final ISshConnectionOwnershipService ownershipService;
    private final Map<String, CachedSnapshot> snapshotCache = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<ServerMonitorSnapshotEntity>> inflight = new ConcurrentHashMap<>();

    public ServerMonitorService(
            ISshSessionPort sshSessionPort,
            IServerMonitorPort serverMonitorPort,
            ISshConnectionOwnershipService ownershipService) {
        this.sshSessionPort = sshSessionPort;
        this.serverMonitorPort = serverMonitorPort;
        this.ownershipService = ownershipService;
    }

    @EventListener
    public void onSshConnectionInvalidated(SshConnectionInvalidatedEvent event) {
        if (event != null && event.connectionId() != null) {
            snapshotCache.remove(event.connectionId());
        }
    }

    @Override
    public ServerMonitorSnapshotEntity getSnapshot(String ownerId, String connectionId) {
        if (connectionId == null || connectionId.isBlank()) {
            throw new IllegalArgumentException("connectionId 不能为空");
        }
        ownershipService.requireOwnership(ownerId, connectionId);
        if (!sshSessionPort.isConnected(connectionId)) {
            snapshotCache.remove(connectionId);
            throw new ServerMonitorUnavailableException("SSH 连接未建立或已断开");
        }
        long now = System.currentTimeMillis();
        CachedSnapshot cached = snapshotCache.get(connectionId);
        if (cached != null && cached.expiresAtMs() > now) {
            return cached.snapshot();
        }
        CompletableFuture<ServerMonitorSnapshotEntity> created = new CompletableFuture<>();
        CompletableFuture<ServerMonitorSnapshotEntity> existing = inflight.putIfAbsent(connectionId, created);
        if (existing != null) {
            try {
                return existing.join();
            } catch (CompletionException error) {
                if (error.getCause() instanceof RuntimeException runtime) {
                    throw runtime;
                }
                throw new ServerMonitorUnavailableException("服务器监控采集失败", error.getCause());
            }
        }
        try {
            ServerMonitorSnapshotEntity snapshot = serverMonitorPort.collectSnapshot(connectionId);
            snapshotCache.put(connectionId, new CachedSnapshot(snapshot, System.currentTimeMillis() + SNAPSHOT_CACHE_TTL_MS));
            created.complete(snapshot);
            return snapshot;
        } catch (Throwable error) {
            created.completeExceptionally(error);
            if (error instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (error instanceof Error err) {
                throw err;
            }
            throw new ServerMonitorUnavailableException("服务器监控采集失败", error);
        } finally {
            inflight.remove(connectionId, created);
        }
    }
}
