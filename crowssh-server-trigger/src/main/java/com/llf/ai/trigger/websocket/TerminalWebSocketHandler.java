package com.llf.ai.trigger.websocket;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llf.ai.domain.ssh.service.ISshTerminalService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.SubProtocolCapable;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * SSH 交互终端 WebSocket 数据面。
 */
@Component
public class TerminalWebSocketHandler extends TextWebSocketHandler implements SubProtocolCapable {

    static final long MAINTENANCE_INTERVAL_MILLIS = 5_000L;
    static final long HEARTBEAT_MILLIS = 15_000L;
    static final long DISCONNECTED_RETENTION_MILLIS = 60_000L;
    static final int MAX_REPLAY_FRAMES = 256;
    static final int MAX_REPLAY_CHARS = 512 * 1024;
    static final int MAX_OUTPUT_CHUNK_CHARS = 32 * 1024;
    static final int MAX_INPUT_CHARS = 64 * 1024;

    private static final CloseStatus REPLACED = new CloseStatus(4001, "replaced");
    private static final CloseStatus TERMINAL_CLOSED = new CloseStatus(4002, "terminal closed");
    private static final Logger DIAGNOSTIC =
            LoggerFactory.getLogger("CROWSSH_TERMINAL_DIAGNOSTIC");

    private final ISshTerminalService terminalService;
    private final ObjectMapper objectMapper;
    private final ScheduledExecutorService maintenanceScheduler;
    private final ExecutorService outputDispatcher;
    private final Map<String, ChannelState> channels = new ConcurrentHashMap<>();
    private final Map<String, SocketBinding> sockets = new ConcurrentHashMap<>();

    public TerminalWebSocketHandler(ISshTerminalService terminalService, ObjectMapper objectMapper) {
        this.terminalService = terminalService;
        this.objectMapper = objectMapper;
        this.maintenanceScheduler = Executors.newScheduledThreadPool(2, new TerminalThreadFactory("terminal-ws-maint-"));
        this.outputDispatcher = Executors.newCachedThreadPool(new TerminalThreadFactory("terminal-ws-push-"));
    }

    @Override
    public List<String> getSubProtocols() {
        return List.of(TerminalWebSocketHandshakeInterceptor.PROTOCOL);
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        Object attribute = session.getAttributes().get(
                TerminalWebSocketHandshakeInterceptor.GRANT_ATTRIBUTE);
        if (!(attribute instanceof TerminalWebSocketTicketService.TicketGrant grant)
                || !terminalService.sessionExists(grant.ownerId(), grant.sessionId())) {
            DIAGNOSTIC.warn("event=ws_rejected socketId={} reason=invalid_session", session.getId());
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }

        WebSocketSession decorated = new ConcurrentWebSocketSessionDecorator(
                session, 10_000, MAX_REPLAY_CHARS * 2);
        ChannelState state;
        while (true) {
            ChannelState candidate = channels.compute(grant.sessionId(), (sessionId, existing) -> {
                if (existing != null && !existing.isClosed()) {
                    if (existing.ownerId.equals(grant.ownerId())) {
                        return existing;
                    }
                    existing.shutdown();
                }
                return new ChannelState(grant.ownerId(), grant.sessionId());
            });
            if (candidate.attach(decorated, grant.resumeAfter())) {
                state = candidate;
                break;
            }
        }
        sockets.put(session.getId(), new SocketBinding(state, decorated));
        DIAGNOSTIC.info("event=ws_connected sessionId={} socketId={} resumeAfter={}",
                grant.sessionId(), session.getId(), grant.resumeAfter());
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        SocketBinding binding = sockets.get(session.getId());
        if (binding == null) {
            return;
        }
        try {
            JsonNode frame = objectMapper.readTree(message.getPayload());
            String type = frame.path("type").asText("");
            switch (type) {
                case "input" -> handleInput(binding.state(), frame);
                case "resize" -> handleResize(binding.state(), frame);
                case "ack" -> binding.state().acknowledge(frame.path("serverSeq").asLong(-1L));
                case "ping" -> binding.state().send(Map.of(
                        "type", "pong",
                        "timestamp", frame.path("timestamp").asLong(System.currentTimeMillis())));
                case "pong" -> {
                    // 客户端仍在线；readTerminal 会同步刷新领域会话活跃时间。
                }
                default -> binding.state().send(Map.of(
                        "type", "error",
                        "code", "UNSUPPORTED_FRAME",
                        "message", "不支持的终端帧类型"));
            }
        } catch (Exception exception) {
            DIAGNOSTIC.warn("event=ws_frame_error sessionId={} socketId={} errorType={} message={}",
                    binding.state().sessionId, session.getId(), exception.getClass().getSimpleName(),
                    sanitize(exception.getMessage()));
            binding.state().send(Map.of(
                    "type", "error",
                    "code", "INVALID_FRAME",
                    "message", "终端消息格式无效"));
        }
    }

    private void handleInput(ChannelState state, JsonNode frame) {
        long clientSeq = frame.path("clientSeq").asLong(-1L);
        String data = frame.path("data").asText(null);
        if (clientSeq < 0 || data == null || data.length() > MAX_INPUT_CHARS) {
            throw new IllegalArgumentException("输入帧参数无效");
        }
        if (!state.acceptClientSequence(clientSeq)) {
            return;
        }
        terminalService.writeTerminal(state.ownerId, state.sessionId, data);
    }

    private void handleResize(ChannelState state, JsonNode frame) {
        int cols = frame.path("cols").asInt(0);
        int rows = frame.path("rows").asInt(0);
        if (cols < 1 || cols > 1000 || rows < 1 || rows > 500) {
            throw new IllegalArgumentException("终端尺寸超出允许范围");
        }
        terminalService.resizeTerminal(state.ownerId, state.sessionId, cols, rows);
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        SocketBinding binding = sockets.get(session.getId());
        if (binding == null) {
            return;
        }
        DIAGNOSTIC.warn("event=ws_transport_error sessionId={} socketId={} errorType={} message={}",
                binding.state().sessionId, session.getId(), exception.getClass().getSimpleName(),
                sanitize(exception.getMessage()));
        binding.state().detach(binding.socket());
        closeQuietly(binding.socket(), CloseStatus.SERVER_ERROR);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        SocketBinding binding = sockets.remove(session.getId());
        if (binding == null) {
            return;
        }
        binding.state().detach(binding.socket());
        DIAGNOSTIC.info("event=ws_disconnected sessionId={} socketId={} closeCode={} reason={}",
                binding.state().sessionId, session.getId(), status.getCode(),
                sanitize(status.getReason()));
    }

    @PreDestroy
    void shutdown() {
        channels.values().forEach(ChannelState::shutdown);
        maintenanceScheduler.shutdownNow();
        outputDispatcher.shutdownNow();
    }

    private final class ChannelState {
        private final String ownerId;
        private final String sessionId;
        private final ArrayDeque<OutputFrame> replay = new ArrayDeque<>();
        private final AtomicBoolean outputPending = new AtomicBoolean();
        private final AtomicBoolean pumpScheduled = new AtomicBoolean();
        private final Runnable outputListener = this::scheduleOutputPush;
        private WebSocketSession socket;
        private ScheduledFuture<?> maintenanceTask;
        private long nextServerSeq;
        private long lastClientSeq = -1L;
        private volatile long lastSendAt = System.currentTimeMillis();
        private long detachedAt;
        private int replayChars;
        private int consecutiveReadErrors;
        private boolean listenerRegistered;
        private volatile boolean closed;

        private ChannelState(String ownerId, String sessionId) {
            this.ownerId = ownerId;
            this.sessionId = sessionId;
        }

        boolean isClosed() {
            return closed;
        }

        boolean attach(WebSocketSession nextSocket, long resumeAfter) {
            WebSocketSession previousToClose = null;
            List<Map<String, ?>> initialPayloads = new ArrayList<>();
            boolean shouldRegisterListener;
            synchronized (this) {
                if (closed) {
                    return false;
                }
                if (socket != null && socket.isOpen()) {
                    previousToClose = socket;
                }
                socket = nextSocket;
                detachedAt = 0L;
                boolean replayTruncated = !replay.isEmpty()
                        && resumeAfter < replay.peekFirst().sequence() - 1L;
                initialPayloads.add(Map.of(
                        "type", "ready",
                        "sessionId", sessionId,
                        "serverSeq", nextServerSeq,
                        "replayTruncated", replayTruncated));
                for (OutputFrame outputFrame : new ArrayList<>(replay)) {
                    if (outputFrame.sequence() > resumeAfter) {
                        initialPayloads.add(outputPayload(outputFrame));
                    }
                }
                if (maintenanceTask == null || maintenanceTask.isDone()) {
                    maintenanceTask = maintenanceScheduler.scheduleWithFixedDelay(
                            this::maintain, MAINTENANCE_INTERVAL_MILLIS, MAINTENANCE_INTERVAL_MILLIS,
                            TimeUnit.MILLISECONDS);
                }
                shouldRegisterListener = !listenerRegistered;
                listenerRegistered = true;
            }
            if (previousToClose != null) {
                closeQuietly(previousToClose, REPLACED);
            }
            for (Map<String, ?> payload : initialPayloads) {
                deliver(nextSocket, payload);
            }
            if (shouldRegisterListener) {
                try {
                    terminalService.registerOutputListener(ownerId, sessionId, outputListener);
                } catch (IllegalArgumentException exception) {
                    scheduleOutputPush();
                    return true;
                }
            }
            // 立即触发一次非阻塞读取，确保在注册监听器前已到达的输出立即可见。
            scheduleOutputPush();
            return true;
        }

        void detach(WebSocketSession candidate) {
            synchronized (this) {
                if (socket != candidate) {
                    return;
                }
                socket = null;
                detachedAt = System.currentTimeMillis();
            }
        }

        boolean acceptClientSequence(long sequence) {
            synchronized (this) {
                if (sequence <= lastClientSeq) {
                    return false;
                }
                lastClientSeq = sequence;
                return true;
            }
        }

        synchronized void acknowledge(long sequence) {
            if (sequence < 0) {
                return;
            }
            while (!replay.isEmpty() && replay.peekFirst().sequence() <= sequence) {
                replayChars -= replay.removeFirst().data().length();
            }
        }

        private void scheduleOutputPush() {
            if (closed) {
                return;
            }
            outputPending.set(true);
            if (pumpScheduled.compareAndSet(false, true)) {
                try {
                    outputDispatcher.execute(this::pumpLoop);
                } catch (RuntimeException rejected) {
                    pumpScheduled.set(false);
                }
            }
        }

        private void pumpLoop() {
            try {
                while (!closed && outputPending.getAndSet(false)) {
                    drainOnce();
                }
            } finally {
                pumpScheduled.set(false);
                if (!closed && outputPending.get()) {
                    scheduleOutputPush();
                }
            }
        }

        private void drainOnce() {
            try {
                String output = terminalService.readTerminal(ownerId, sessionId);
                synchronized (this) {
                    consecutiveReadErrors = 0;
                }
                if (output != null && !output.isEmpty()) {
                    appendOutput(output);
                }
            } catch (IllegalArgumentException exception) {
                send(Map.of("type", "terminal_closed", "message", exception.getMessage()));
                WebSocketSession current = currentSocket();
                closeQuietly(current, TERMINAL_CLOSED);
                shutdown();
                channels.remove(sessionId, this);
                DIAGNOSTIC.warn("event=terminal_invalid sessionId={} message={}",
                        sessionId, sanitize(exception.getMessage()));
            } catch (RuntimeException exception) {
                int errors;
                WebSocketSession current;
                synchronized (this) {
                    consecutiveReadErrors++;
                    errors = consecutiveReadErrors;
                    current = socket;
                }
                DIAGNOSTIC.warn("event=terminal_read_error sessionId={} attempt={} errorType={} message={}",
                        sessionId, errors, exception.getClass().getSimpleName(),
                        sanitize(exception.getMessage()));
                if (errors >= 3 && current != null) {
                    send(Map.of("type", "error", "code", "READ_FAILED",
                            "message", "终端输出读取异常"));
                    closeQuietly(current, CloseStatus.SERVER_ERROR);
                }
            }
        }

        private void maintain() {
            long now = System.currentTimeMillis();
            boolean expired = false;
            int unackedFrames = 0;
            WebSocketSession pingTarget = null;
            synchronized (this) {
                if (closed) {
                    return;
                }
                if (socket == null && detachedAt > 0
                        && now - detachedAt >= DISCONNECTED_RETENTION_MILLIS) {
                    expired = true;
                    unackedFrames = replay.size();
                } else if (socket != null && now - lastSendAt >= HEARTBEAT_MILLIS) {
                    pingTarget = socket;
                }
            }
            if (expired) {
                shutdown();
                channels.remove(sessionId, this);
                try {
                    terminalService.closeTerminal(ownerId, sessionId);
                } catch (RuntimeException exception) {
                    DIAGNOSTIC.warn("event=ws_retention_close_error sessionId={} errorType={} message={}",
                            sessionId, exception.getClass().getSimpleName(),
                            sanitize(exception.getMessage()));
                }
                DIAGNOSTIC.info("event=ws_retention_expired sessionId={} unackedFrames={}",
                        sessionId, unackedFrames);
                return;
            }
            if (pingTarget != null) {
                deliver(pingTarget, Map.of("type", "ping", "timestamp", now));
            }
        }

        private void appendOutput(String output) {
            List<Map<String, ?>> payloads = new ArrayList<>();
            WebSocketSession target;
            synchronized (this) {
                target = socket;
                for (int offset = 0; offset < output.length(); ) {
                    int end = Math.min(output.length(), offset + MAX_OUTPUT_CHUNK_CHARS);
                    if (end < output.length() && end > offset + 1
                            && Character.isHighSurrogate(output.charAt(end - 1))) {
                        end--;
                    }
                    String chunk = output.substring(offset, end);
                    offset = end;
                    OutputFrame frame = new OutputFrame(++nextServerSeq, chunk);
                    replay.addLast(frame);
                    replayChars += chunk.length();
                    while (replay.size() > MAX_REPLAY_FRAMES || replayChars > MAX_REPLAY_CHARS) {
                        replayChars -= replay.removeFirst().data().length();
                    }
                    payloads.add(outputPayload(frame));
                }
            }
            if (target != null) {
                for (Map<String, ?> payload : payloads) {
                    deliver(target, payload);
                }
            }
        }

        private Map<String, ?> outputPayload(OutputFrame frame) {
            return Map.of(
                    "type", "output",
                    "serverSeq", frame.sequence(),
                    "data", frame.data());
        }

        private synchronized WebSocketSession currentSocket() {
            return socket;
        }

        void send(Map<String, ?> payload) {
            deliver(currentSocket(), payload);
        }

        private void deliver(WebSocketSession current, Map<String, ?> payload) {
            if (current == null || !current.isOpen()) {
                return;
            }
            try {
                current.sendMessage(new TextMessage(objectMapper.writeValueAsString(payload)));
                lastSendAt = System.currentTimeMillis();
            } catch (Exception exception) {
                DIAGNOSTIC.warn("event=ws_send_error sessionId={} socketId={} errorType={} message={}",
                        sessionId, current.getId(), exception.getClass().getSimpleName(),
                        sanitize(exception.getMessage()));
                detach(current);
                closeQuietly(current, CloseStatus.SERVER_ERROR);
            }
        }

        void shutdown() {
            WebSocketSession current;
            boolean shouldUnregister;
            synchronized (this) {
                if (closed) {
                    return;
                }
                closed = true;
                if (maintenanceTask != null) {
                    maintenanceTask.cancel(false);
                    maintenanceTask = null;
                }
                current = socket;
                socket = null;
                shouldUnregister = listenerRegistered;
                listenerRegistered = false;
            }
            try {
                if (shouldUnregister) {
                    terminalService.unregisterOutputListener(ownerId, sessionId, outputListener);
                }
            } catch (RuntimeException ignored) {
            }
            if (current != null) {
                closeQuietly(current, CloseStatus.GOING_AWAY);
            }
        }
    }

    private static void closeQuietly(WebSocketSession session, CloseStatus status) {
        if (session == null || !session.isOpen()) {
            return;
        }
        try {
            session.close(status);
        } catch (IOException ignored) {
        }
    }

    private static String sanitize(String value) {
        if (value == null || value.isBlank()) {
            return "none";
        }
        String sanitized = value.replace('\r', ' ').replace('\n', ' ');
        return sanitized.length() > 160 ? sanitized.substring(0, 160) : sanitized;
    }

    private record SocketBinding(ChannelState state, WebSocketSession socket) {
    }

    private record OutputFrame(long sequence, String data) {
    }

    private static final class TerminalThreadFactory implements ThreadFactory {
        private final AtomicInteger sequence = new AtomicInteger();
        private final String prefix;

        private TerminalThreadFactory(String prefix) {
            this.prefix = prefix;
        }

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, prefix + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }
}
