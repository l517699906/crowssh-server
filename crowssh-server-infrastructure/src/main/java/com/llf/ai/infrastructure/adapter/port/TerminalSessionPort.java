package com.llf.ai.infrastructure.adapter.port;

import com.llf.ai.domain.ssh.adapter.port.CommandExecutionResult;
import com.llf.ai.domain.ssh.adapter.port.ITerminalSessionPort;
import lombok.extern.slf4j.Slf4j;
import net.schmizz.sshj.connection.channel.direct.PTYMode;
import net.schmizz.sshj.connection.channel.direct.Session;
import net.schmizz.sshj.connection.channel.direct.Signal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 终端会话管理器
 * 基础设施层实现，管理 Shell 通道的创建、读写、关闭
 *
 * @author llf
 */
@Slf4j
@Component
public class TerminalSessionPort implements ITerminalSessionPort {

    private static final int WRITE_MAX_RETRIES = 2;
    private static final Logger DIAGNOSTIC =
            LoggerFactory.getLogger("CROWSSH_TERMINAL_DIAGNOSTIC");
    private static final String TERMINAL_TYPE = "xterm-256color";
    private static final long COMMAND_CANCEL_GRACE_MS = 2000;
    private static final long OUTPUT_DRAIN_TIMEOUT_MS = 2000;
    private static final long INITIAL_SHELL_OUTPUT_TIMEOUT_MS = 3000;
    private static final long SHELL_INTEGRATION_READY_TIMEOUT_MS = 2000;
    private static final int MAX_FRONT_BUFFER_CHARS = 2 * 1024 * 1024;
    private static final int MAX_AI_COMMAND_RESULT_CHARS = 1024 * 1024;
    private static final String BUFFER_TRUNCATED_NOTICE = "[终端输出缓冲已截断]\r\n";
    private static final String RESULT_TRUNCATED_MARKER = "\n[输出已截断]";
    private static final String WORKING_DIRECTORY_SHELL_INTEGRATION_READY_SEQUENCE =
            "\u001B]777;crowssh-shell-integration-ready\u0007";

    private final SshSessionPort sshSessionService;

    public TerminalSessionPort(SshSessionPort sshSessionService) {
        this.sshSessionService = sshSessionService;
    }

    /** sessionId -> Shell 通道 */
    private final Map<String, Session.Shell> channels = new ConcurrentHashMap<>();

    /** sessionId -> SSH 连接ID，用于为 AI 命令创建独立 exec channel */
    private final Map<String, String> connectionIds = new ConcurrentHashMap<>();

    /** sessionId -> 输出流 */
    private final Map<String, OutputStream> outputStreams = new ConcurrentHashMap<>();

    /** sessionId -> 输入流 */
    private final Map<String, InputStream> inputStreams = new ConcurrentHashMap<>();

    /** sessionId -> 未读输出缓冲区（前端轮询消费） */
    private final Map<String, StringBuilder> outputBuffers = new ConcurrentHashMap<>();

    /** sessionId -> 读取线程是否存活 */
    private final Map<String, Boolean> readerAlive = new ConcurrentHashMap<>();

    /** sessionId -> 人工终端输入锁 */
    private final Map<String, ReentrantLock> terminalWriteLocks = new ConcurrentHashMap<>();

    /** sessionId -> AI 命令锁，同一终端绑定的 AI 命令保持串行 */
    private final Map<String, ReentrantLock> commandExecutionLocks = new ConcurrentHashMap<>();

    /** sessionId -> 当前运行中的 AI exec channel */
    private final Map<String, Session.Command> activeCommands = new ConcurrentHashMap<>();

    /** sessionId -> 持久交互 Shell 最近上报的工作目录 */
    private final Map<String, String> workingDirectories = new ConcurrentHashMap<>();

    /** sessionId -> OSC 7 流式解析器 */
    private final Map<String, TerminalWorkingDirectoryTracker> workingDirectoryTrackers = new ConcurrentHashMap<>();

    /** sessionId -> Shell 集成命令回显过滤器 */
    private final Map<String, OneShotTerminalOutputFilter> shellIntegrationOutputFilters = new ConcurrentHashMap<>();

    /** sessionId -> 输出到达通知监听器 */
    private final Map<String, CopyOnWriteArrayList<Runnable>> outputListeners = new ConcurrentHashMap<>();

    /** sessionId -> 初始输出与集成就绪等待锁 */
    private final Map<String, Object> lifecycleMonitors = new ConcurrentHashMap<>();

    @Override
    public String openTerminal(String connectionId, int cols, int rows) {
        String sessionId = UUID.randomUUID().toString().replace("-", "");
        String oscHost = "crowssh-" + UUID.randomUUID().toString().replace("-", "");
        Object monitor = new Object();

        try {
            Session.Shell channel = openShell(connectionId, cols, rows);

            InputStream in = channel.getInputStream();
            OutputStream out = channel.getOutputStream();

            channels.put(sessionId, channel);
            connectionIds.put(sessionId, connectionId);
            inputStreams.put(sessionId, in);
            outputStreams.put(sessionId, out);
            outputBuffers.put(sessionId, new StringBuilder());
            lifecycleMonitors.put(sessionId, monitor);
            workingDirectoryTrackers.put(sessionId, new TerminalWorkingDirectoryTracker(
                    oscHost, workingDirectory -> recordTrackedWorkingDirectory(sessionId, workingDirectory)));
            // 启动输出读取线程，持续读取 shell 输出到缓冲区
            startOutputReader(sessionId, in);

            StringBuilder buffer = outputBuffers.get(sessionId);
            try {
                waitForInitialShellOutput(buffer, monitor);

                OneShotTerminalOutputFilter outputFilter =
                        new OneShotTerminalOutputFilter(WORKING_DIRECTORY_SHELL_INTEGRATION_READY_SEQUENCE);
                shellIntegrationOutputFilters.put(sessionId, outputFilter);
                installWorkingDirectoryTracking(sessionId, out, oscHost);
                waitForShellIntegrationReady(sessionId, outputFilter, out, monitor);
            } finally {
                lifecycleMonitors.remove(sessionId, monitor);
            }

            log.info("终端会话打开成功 sessionId={} connectionId={}", sessionId, connectionId);
            return sessionId;

        } catch (Exception e) {
            log.error("打开终端会话失败 connectionId={}", connectionId, e);
            DIAGNOSTIC.error("event=terminal_open_error sessionId={} connectionId={} errorType={} message={}",
                    sessionId, connectionId, e.getClass().getSimpleName(), sanitize(e.getMessage()));
            cleanup(sessionId);
            throw new RuntimeException("打开终端失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void write(String sessionId, String command) {
        ReentrantLock commandLock = terminalWriteLocks.computeIfAbsent(sessionId, key -> new ReentrantLock());
        commandLock.lock();
        try {
            ensureSessionOpen(sessionId);

            OutputStream out = outputStreams.get(sessionId);
            if (out == null) {
                throw new IllegalArgumentException("终端会话不存在或已关闭 sessionId=" + sessionId);
            }

            IOException lastError = null;
            for (int attempt = 1; attempt <= WRITE_MAX_RETRIES; attempt++) {
                try {
                    out.write(command.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    return; // 成功
                } catch (IOException e) {
                    lastError = e;
                    log.warn("写入终端失败 (attempt={}/{}) sessionId={} reason={}",
                            attempt, WRITE_MAX_RETRIES, sessionId, e.getMessage());
                    DIAGNOSTIC.warn("event=terminal_write_error sessionId={} attempt={} errorType={} message={}",
                            sessionId, attempt, e.getClass().getSimpleName(), sanitize(e.getMessage()));
                    if (!sessionExists(sessionId)) {
                        break;
                    }
                    // 最后一次重试后抛出异常
                    if (attempt == WRITE_MAX_RETRIES) {
                        break;
                    }
                    // 短暂等待后重试
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
            cleanup(sessionId);
            log.error("写入终端失败 (已重试 {} 次) sessionId={}", WRITE_MAX_RETRIES, sessionId, lastError);
            throw new RuntimeException("终端会话已断开，无法写入: "
                    + (lastError == null ? "未知错误" : lastError.getMessage()), lastError);
        } finally {
            commandLock.unlock();
        }
    }

    @Override
    public String read(String sessionId) {
        StringBuilder buffer = outputBuffers.get(sessionId);
        if (buffer == null) {
            throw new IllegalArgumentException("终端会话不存在或已关闭 sessionId=" + sessionId);
        }

        // 非阻塞：直接返回缓冲区当前内容，不等
        // 前端轮询本身就是等待机制，不需要后端再等
        synchronized (buffer) {
            if (buffer.isEmpty()) {
                return "";
            }
            String output = buffer.toString();
            buffer.setLength(0);
            return output;
        }
    }

    /**
     * 在独立 SSH exec channel 中执行 AI 命令。
     * <p>
     * 命令不会写入持久交互 Shell，因此超时、set -e、exit 或前台进程都不会污染终端会话。
     * stdout 和 stderr 会同时镜像到前端终端缓冲区。
     */
    @Override
    public String executeCommandAndWait(String sessionId, String command, long timeoutMs) {
        return executeCommandAndWaitResult(sessionId, command, timeoutMs).output();
    }

    @Override
    public CommandExecutionResult executeCommandAndWaitResult(String sessionId, String command, long timeoutMs) {
        ensureSessionOpen(sessionId);

        ReentrantLock commandLock = commandExecutionLocks.computeIfAbsent(
                sessionId, key -> new ReentrantLock(true));
        try {
            commandLock.lockInterruptibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException("AI 命令在等待执行锁时已取消");
        }
        try {
            return executeCommandInExecChannel(sessionId, command, timeoutMs);
        } finally {
            commandLock.unlock();
        }
    }

    private CommandExecutionResult executeCommandInExecChannel(
            String sessionId,
            String command,
            long timeoutMs) {
        ensureSessionOpen(sessionId);

        String connectionId = connectionIds.get(sessionId);
        if (connectionId == null || connectionId.isBlank()) {
            throw new IllegalStateException("终端未绑定 SSH 连接 sessionId=" + sessionId);
        }

        StringBuilder frontBuffer = outputBuffers.get(sessionId);
        if (frontBuffer == null) {
            throw new IllegalArgumentException("终端会话不存在或已关闭 sessionId=" + sessionId);
        }

        String safeCommand = command == null ? "" : command;
        String execCommandText = commandInWorkingDirectory(safeCommand, workingDirectories.get(sessionId));
        BoundedCommandBuffer resultBuffer = new BoundedCommandBuffer(MAX_AI_COMMAND_RESULT_CHARS);
        Session execSession = null;
        Session.Command execCommand = null;
        Thread stdoutReader = null;
        Thread stderrReader = null;
        boolean timedOut = false;
        try {
            appendToTerminal(sessionId, frontBuffer, "\r\n$ " + safeCommand + "\r\n");

            execSession = sshSessionService.openSession(connectionId);
            execCommand = execSession.exec(execCommandText);
            activeCommands.put(sessionId, execCommand);
            ensureSessionOpen(sessionId);
            stdoutReader = startCommandOutputReader(
                    sessionId, "stdout", execCommand.getInputStream(), resultBuffer, frontBuffer);
            stderrReader = startCommandOutputReader(
                    sessionId, "stderr", execCommand.getErrorStream(), resultBuffer, frontBuffer);

            execCommand.join(timeoutMs, TimeUnit.MILLISECONDS);
            timedOut = execCommand.isOpen();

            if (timedOut) {
                log.warn("AI 命令执行超时，终止独立 exec channel sessionId={} commandLength={}",
                        sessionId, safeCommand.length());
                signalCommand(execCommand, Signal.TERM, sessionId);
                execCommand.join(COMMAND_CANCEL_GRACE_MS, TimeUnit.MILLISECONDS);
            }

            if (!timedOut) {
                joinOutputReaders(stdoutReader, stderrReader, OUTPUT_DRAIN_TIMEOUT_MS);
            }

            closeQuietly(execCommand, "AI 命令 channel", sessionId);
            joinOutputReaders(stdoutReader, stderrReader, OUTPUT_DRAIN_TIMEOUT_MS);

            String output = normalizeCommandOutput(resultBuffer.text());

            if (timedOut) {
                return new CommandExecutionResult(output, -1, true, false);
            }

            Integer exitStatus = execCommand.getExitStatus();
            boolean exitCodeKnown = exitStatus != null;
            int exitCode = exitCodeKnown ? exitStatus : -1;

            log.info("AI 命令执行完成 sessionId={} outputLength={} exitCode={} exitCodeKnown={}",
                    sessionId, output.length(), exitCode, exitCodeKnown);
            return new CommandExecutionResult(output, exitCode, false, exitCodeKnown);
        } catch (IOException e) {
            throw new RuntimeException("创建 SSH exec channel 失败: " + e.getMessage(), e);
        } finally {
            if (execCommand != null) {
                activeCommands.remove(sessionId, execCommand);
                if (execCommand.isOpen()) {
                    closeQuietly(execCommand, "AI 命令 channel", sessionId);
                }
            }
            joinOutputReadersQuietly(stdoutReader, stderrReader, OUTPUT_DRAIN_TIMEOUT_MS);
            closeQuietly(execSession, "AI exec session", sessionId);
        }
    }

    @Override
    public boolean cancelActiveCommand(String sessionId) {
        Session.Command command = activeCommands.get(sessionId);
        if (command == null) {
            return false;
        }
        signalCommand(command, Signal.TERM, sessionId);
        closeQuietly(command, "AI 命令 channel", sessionId);
        return true;
    }

    private Thread startCommandOutputReader(
            String sessionId,
            String streamName,
            InputStream input,
            BoundedCommandBuffer resultBuffer,
            StringBuilder frontBuffer) {
        Thread reader = new Thread(() -> {
            byte[] bytes = new byte[4096];
            Utf8StreamDecoder decoder = new Utf8StreamDecoder();
            try {
                while (true) {
                    int length;
                    try {
                        length = input.read(bytes);
                    } catch (java.net.SocketTimeoutException e) {
                        continue;
                    }
                    if (length < 0) {
                        String tail = decoder.finish();
                        if (!tail.isEmpty()) {
                            resultBuffer.append(tail);
                            appendToTerminal(sessionId, frontBuffer, normalizeTerminalOutput(tail));
                        }
                        return;
                    }
                    String text = decoder.decode(bytes, 0, length);
                    if (!text.isEmpty()) {
                        resultBuffer.append(text);
                        appendToTerminal(sessionId, frontBuffer, normalizeTerminalOutput(text));
                    }
                }
            } catch (IOException e) {
                log.debug("读取 AI 命令{}失败 sessionId={} reason={}",
                        streamName, sessionId, e.getMessage());
            }
        }, "ai-command-" + streamName + "-" + sessionId);
        reader.setDaemon(true);
        reader.start();
        return reader;
    }

    private void joinOutputReaders(Thread stdoutReader, Thread stderrReader, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        joinOutputReader(stdoutReader, deadline);
        joinOutputReader(stderrReader, deadline);
    }

    private void joinOutputReadersQuietly(Thread stdoutReader, Thread stderrReader, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        joinOutputReaderQuietly(stdoutReader, deadline);
        joinOutputReaderQuietly(stderrReader, deadline);
    }

    private void joinOutputReader(Thread reader, long deadline) {
        if (reader == null) {
            return;
        }
        long remaining = deadline - System.currentTimeMillis();
        if (remaining <= 0) {
            return;
        }
        try {
            reader.join(remaining);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待 AI 命令输出被中断", e);
        }
    }

    private void joinOutputReaderQuietly(Thread reader, long deadline) {
        if (reader == null || !reader.isAlive()) {
            return;
        }
        long remaining = deadline - System.currentTimeMillis();
        if (remaining <= 0) {
            return;
        }
        boolean interrupted = Thread.interrupted();
        try {
            reader.join(remaining);
        } catch (InterruptedException e) {
            interrupted = true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void signalCommand(Session.Command command, Signal signal, String sessionId) {
        try {
            command.signal(signal);
        } catch (IOException | RuntimeException e) {
            log.debug("发送 AI 命令终止信号失败 sessionId={} reason={}", sessionId, e.getMessage());
        }
    }

    private void appendToTerminal(String sessionId, StringBuilder buffer, String text) {
        if (buffer == null || text == null || text.isEmpty()) {
            return;
        }
        synchronized (buffer) {
            appendBounded(buffer, text);
        }
        notifyOutputListeners(sessionId);
    }

    private static void appendBounded(StringBuilder buffer, String text) {
        buffer.append(text);
        if (buffer.length() > MAX_FRONT_BUFFER_CHARS) {
            int keepLength = MAX_FRONT_BUFFER_CHARS / 2;
            int deleteEnd = buffer.length() - keepLength;
            if (deleteEnd > 0 && deleteEnd < buffer.length()
                    && Character.isLowSurrogate(buffer.charAt(deleteEnd))) {
                deleteEnd++;
            }
            buffer.delete(0, deleteEnd);
            if (!buffer.toString().startsWith(BUFFER_TRUNCATED_NOTICE)) {
                buffer.insert(0, BUFFER_TRUNCATED_NOTICE);
            }
        }
    }

    private String normalizeTerminalOutput(String output) {
        return output.replace("\r\n", "\n").replace("\n", "\r\n");
    }

    private String normalizeCommandOutput(String output) {
        return output.replace("\r", "").stripTrailing();
    }

    private void closeQuietly(Closeable closeable, String resourceName, String sessionId) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException e) {
            log.debug("关闭{}失败 sessionId={} reason={}", resourceName, sessionId, e.getMessage());
        }
    }

    @Override
    public void resize(String sessionId, int cols, int rows) {
        Session.Shell channel = channels.get(sessionId);
        if (channel == null || !channel.isOpen() || channel.isEOF()) {
            throw new IllegalArgumentException("终端会话不存在或已关闭 sessionId=" + sessionId);
        }

        try {
            channel.changeWindowDimensions(cols, rows, 0, 0);
            log.debug("终端大小已调整 sessionId={} {}x{}", sessionId, cols, rows);
        } catch (Exception e) {
            log.error("调整终端大小失败 sessionId={}", sessionId, e);
            throw new RuntimeException("调整终端大小失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void closeSession(String sessionId) {
        log.info("关闭终端会话 sessionId={}", sessionId);
        cleanup(sessionId);
    }

    @Override
    public boolean sessionExists(String sessionId) {
        Session.Shell channel = channels.get(sessionId);
        return channel != null
                && channel.isOpen()
                && !channel.isEOF()
                && outputStreams.containsKey(sessionId)
                && Boolean.TRUE.equals(readerAlive.get(sessionId));
    }

    @Override
    public void registerOutputListener(String sessionId, Runnable onOutput) {
        if (sessionId == null || onOutput == null || !sessionExists(sessionId)) {
            return;
        }
        outputListeners.computeIfAbsent(sessionId, key -> new CopyOnWriteArrayList<>())
                .addIfAbsent(onOutput);
    }

    @Override
    public void unregisterOutputListener(String sessionId, Runnable onOutput) {
        if (sessionId == null || onOutput == null) {
            return;
        }
        CopyOnWriteArrayList<Runnable> listeners = outputListeners.get(sessionId);
        if (listeners != null) {
            listeners.remove(onOutput);
        }
    }

    private void notifyOutputListeners(String sessionId) {
        CopyOnWriteArrayList<Runnable> listeners = outputListeners.get(sessionId);
        if (listeners == null || listeners.isEmpty()) {
            return;
        }
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (RuntimeException e) {
                log.debug("触发终端输出监听器异常 sessionId={} reason={}", sessionId, e.getMessage());
            }
        }
    }

    // ========== 内部方法 ==========

    private Session.Shell openShell(String connectionId, int cols, int rows) throws IOException {
        Session session = sshSessionService.openSession(connectionId);
        try {
            session.allocatePTY(TERMINAL_TYPE, cols, rows, 0, 0,
                    Collections.<PTYMode, Integer>emptyMap());
            return session.startShell();
        } catch (IOException | RuntimeException e) {
            try {
                session.close();
            } catch (IOException closeException) {
                e.addSuppressed(closeException);
            }
            throw e;
        }
    }

    private void installWorkingDirectoryTracking(String sessionId, OutputStream output, String oscHost)
            throws IOException {
        String command = " __crowssh_emit_cwd() { printf '\\033]7;file://" + oscHost + "%s\\007' \"$PWD\"; }; "
                + "if [ -n \"${BASH_VERSION:-}\" ]; then "
                + "case \";${PROMPT_COMMAND:-};\" in *\";__crowssh_emit_cwd;\"*) ;; "
                + "*) PROMPT_COMMAND=\"__crowssh_emit_cwd${PROMPT_COMMAND:+;$PROMPT_COMMAND}\" ;; esac; "
                + "elif [ -n \"${ZSH_VERSION:-}\" ]; then "
                + "autoload -Uz add-zsh-hook >/dev/null 2>&1 "
                + "&& add-zsh-hook precmd __crowssh_emit_cwd; "
                + "else PS1='$(__crowssh_emit_cwd)'\"${PS1:-}\"; fi; "
                + "printf '\\033]777;crowssh-shell-integration-ready\\007'; "
                + "__crowssh_emit_cwd";
        output.write((command + "\r").getBytes(StandardCharsets.UTF_8));
        output.flush();
        log.debug("已安装终端工作目录跟踪 sessionId={}", sessionId);
    }

    private void waitForInitialShellOutput(StringBuilder buffer, Object monitor) {
        long waitDeadline = System.currentTimeMillis() + INITIAL_SHELL_OUTPUT_TIMEOUT_MS;
        synchronized (monitor) {
            while (System.currentTimeMillis() < waitDeadline) {
                synchronized (buffer) {
                    if (!buffer.isEmpty()) {
                        return;
                    }
                }
                long remaining = waitDeadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    break;
                }
                try {
                    monitor.wait(Math.min(remaining, 100L));
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void waitForShellIntegrationReady(
            String sessionId,
            OneShotTerminalOutputFilter outputFilter,
            OutputStream output,
            Object monitor) {
        long waitDeadline = System.currentTimeMillis() + SHELL_INTEGRATION_READY_TIMEOUT_MS;
        synchronized (monitor) {
            while (System.currentTimeMillis() < waitDeadline && !outputFilter.isComplete()) {
                long remaining = waitDeadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    break;
                }
                try {
                    monitor.wait(Math.min(remaining, 100L));
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        boolean ready = outputFilter.release();
        boolean promptMayHaveBeenSuppressed = !ready && outputFilter.hasSuppressedOutput();
        shellIntegrationOutputFilters.remove(sessionId, outputFilter);
        if (!ready) {
            log.warn("终端 Shell 集成安装确认超时，已恢复输出 sessionId={}", sessionId);
            if (promptMayHaveBeenSuppressed) {
                requestShellPromptRedraw(sessionId, output);
            }
        }
    }

    private void requestShellPromptRedraw(String sessionId, OutputStream output) {
        try {
            output.write('\r');
            output.flush();
        } catch (IOException e) {
            log.warn("终端 Shell 集成超时后提示符重绘失败 sessionId={} reason={}", sessionId, e.getMessage());
        }
    }

    private void recordTrackedWorkingDirectory(String sessionId, String workingDirectory) {
        if (!Boolean.TRUE.equals(readerAlive.get(sessionId)) || workingDirectory == null) {
            return;
        }
        String normalized = workingDirectory.trim();
        if (normalized.isEmpty()
                || normalized.length() > 4096
                || normalized.indexOf('\0') >= 0
                || normalized.indexOf('\r') >= 0
                || normalized.indexOf('\n') >= 0) {
            return;
        }
        workingDirectories.put(sessionId, normalized);
        log.debug("终端工作目录已更新 sessionId={} cwd={}", sessionId, normalized);
    }

    @Override
    public void updateWorkingDirectory(String sessionId, String workingDirectory) {
        if (workingDirectory == null) {
            throw new IllegalArgumentException("工作目录不能为空");
        }
        String normalized = workingDirectory.trim();
        if (normalized.isEmpty()
                || normalized.length() > 4096
                || !normalized.startsWith("/")
                || normalized.indexOf('\0') >= 0
                || normalized.indexOf('\r') >= 0
                || normalized.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("工作目录格式无效");
        }
        ensureSessionOpen(sessionId);
        workingDirectories.put(sessionId, normalized);
        log.debug("已同步本地终端工作目录 sessionId={} cwd={}", sessionId, normalized);
    }

    private String commandInWorkingDirectory(String command, String workingDirectory) {
        if (command == null || command.isBlank() || workingDirectory == null || workingDirectory.isBlank()) {
            return command;
        }
        return "cd -- " + quoteShellArgument(workingDirectory) + " && " + command;
    }

    private String quoteShellArgument(String value) {
        return "'" + value.replace("'", "'\"'\"'") + "'";
    }

    /**
     * 启动输出读取线程
     * SocketTimeoutException 时继续循环（不是真正的断连），
     * 只有 EOF（-1）或真正的 IOException 才退出。
     */
    private void startOutputReader(String sessionId, InputStream in) {
        readerAlive.put(sessionId, true);
        Thread reader = new Thread(() -> {
            byte[] buf = new byte[4096];
            Utf8StreamDecoder decoder = new Utf8StreamDecoder();
            try {
                while (Boolean.TRUE.equals(readerAlive.get(sessionId))) {
                    int len;
                    try {
                        len = in.read(buf);
                    } catch (java.net.SocketTimeoutException e) {
                        log.debug("终端读取超时，继续等待 sessionId={}", sessionId);
                        continue;
                    }
                    if (len == -1) {
                        log.warn("终端 Shell Channel EOF sessionId={}", sessionId);
                        DIAGNOSTIC.warn("event=terminal_reader_eof sessionId={}", sessionId);
                        String tail = decoder.finish();
                        if (!tail.isEmpty()) {
                            StringBuilder buffer = outputBuffers.get(sessionId);
                            appendToTerminal(sessionId, buffer, tail);
                        }
                        break;
                    }
                    TerminalWorkingDirectoryTracker tracker = workingDirectoryTrackers.get(sessionId);
                    if (tracker != null) {
                        tracker.accept(buf, 0, len);
                    }
                    OneShotTerminalOutputFilter outputFilter = shellIntegrationOutputFilters.get(sessionId);
                    String text;
                    if (outputFilter == null) {
                        text = len == 0 ? "" : decoder.decode(buf, 0, len);
                    } else {
                        byte[] visibleBytes = outputFilter.filter(buf, 0, len);
                        text = visibleBytes.length == 0
                                ? ""
                                : decoder.decode(visibleBytes, 0, visibleBytes.length);
                    }
                    if (!text.isEmpty()) {
                        StringBuilder buffer = outputBuffers.get(sessionId);
                        appendToTerminal(sessionId, buffer, text);
                    }
                    Object monitor = lifecycleMonitors.get(sessionId);
                    if (monitor != null) {
                        synchronized (monitor) {
                            monitor.notifyAll();
                        }
                    }
                }
            } catch (IOException e) {
                log.debug("终端输出读取异常 sessionId={} reason={}", sessionId, e.getMessage());
                DIAGNOSTIC.warn("event=terminal_reader_error sessionId={} errorType={} message={}",
                        sessionId, e.getClass().getSimpleName(), sanitize(e.getMessage()));
            } finally {
                readerAlive.computeIfPresent(sessionId, (key, value) -> false);

                Session.Shell channel = channels.get(sessionId);
                boolean channelOpen = channel != null && channel.isOpen();
                boolean channelEof = channel != null && channel.isEOF();
                log.warn("终端输出读取线程退出 sessionId={} channelOpen={} channelEof={}",
                        sessionId, channelOpen, channelEof);
                DIAGNOSTIC.warn("event=terminal_reader_exit sessionId={} channelOpen={} channelEof={}",
                        sessionId, channelOpen, channelEof);

                cleanup(sessionId);
            }
        }, "terminal-reader-" + sessionId);
        reader.setDaemon(true);
        reader.start();
    }

    /**
     * 校验底层 Shell 通道是否仍然可用。
     */
    private void ensureSessionOpen(String sessionId) {
        if (sessionExists(sessionId)) {
            return;
        }
        cleanup(sessionId);
        throw new IllegalStateException("终端会话不存在或已断开 sessionId=" + sessionId);
    }

    /**
     * 清理资源
     */
    private void cleanup(String sessionId) {
        readerAlive.remove(sessionId);

        Session.Command activeCommand = activeCommands.remove(sessionId);
        if (activeCommand != null && activeCommand.isOpen()) {
            signalCommand(activeCommand, Signal.TERM, sessionId);
        }
        closeQuietly(activeCommand, "AI 命令 channel", sessionId);

        Session.Shell channel = channels.remove(sessionId);
        if (channel != null) {
            try {
                channel.close();
            } catch (IOException e) {
                log.debug("关闭终端 Shell 通道失败 sessionId={} reason={}", sessionId, e.getMessage());
            }
        }

        try {
            OutputStream out = outputStreams.remove(sessionId);
            if (out != null) {
                out.close();
            }
        } catch (IOException e) {
            log.debug("关闭终端输出流失败 sessionId={} reason={}", sessionId, e.getMessage());
        }

        try {
            InputStream in = inputStreams.remove(sessionId);
            if (in != null) {
                in.close();
            }
        } catch (IOException e) {
            log.debug("关闭终端输入流失败 sessionId={} reason={}", sessionId, e.getMessage());
        }

        outputBuffers.remove(sessionId);
        connectionIds.remove(sessionId);
        workingDirectories.remove(sessionId);
        workingDirectoryTrackers.remove(sessionId);
        shellIntegrationOutputFilters.remove(sessionId);
        outputListeners.remove(sessionId);
        Object monitor = lifecycleMonitors.remove(sessionId);
        if (monitor != null) {
            synchronized (monitor) {
                monitor.notifyAll();
            }
        }
        terminalWriteLocks.remove(sessionId);
        commandExecutionLocks.remove(sessionId);
    }

    private static final class BoundedCommandBuffer {
        private final int maxChars;
        private final StringBuilder buffer = new StringBuilder();
        private boolean truncated;

        private BoundedCommandBuffer(int maxChars) {
            this.maxChars = maxChars;
        }

        private synchronized void append(String text) {
            if (truncated || text == null || text.isEmpty()) {
                return;
            }
            int remaining = maxChars - buffer.length();
            if (remaining <= 0) {
                truncated = true;
                return;
            }
            if (text.length() <= remaining) {
                buffer.append(text);
            } else {
                int end = remaining;
                if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
                    end--;
                }
                buffer.append(text, 0, end);
                buffer.append(RESULT_TRUNCATED_MARKER);
                truncated = true;
            }
        }

        private synchronized String text() {
            return buffer.toString();
        }
    }

    /**
     * Stateful UTF-8 stream decoder preserving trailing multi-byte sequences across read chunks.
     */
    static final class Utf8StreamDecoder {
        private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        private byte[] pending = new byte[0];

        synchronized String decode(byte[] input, int offset, int length) {
            if (input == null || length <= 0) {
                return "";
            }
            byte[] combined;
            if (pending.length == 0) {
                combined = input;
            } else {
                combined = new byte[pending.length + length];
                System.arraycopy(pending, 0, combined, 0, pending.length);
                System.arraycopy(input, offset, combined, pending.length, length);
                offset = 0;
                length = combined.length;
                pending = new byte[0];
            }
            ByteBuffer in = ByteBuffer.wrap(combined, offset, length);
            CharBuffer out = CharBuffer.allocate(length + 4);
            CoderResult result = decoder.decode(in, out, false);
            if (result.isError()) {
                // CodingErrorAction.REPLACE handles malformed bytes; shouldn't occur here.
            }
            if (in.hasRemaining()) {
                pending = new byte[in.remaining()];
                in.get(pending);
            }
            out.flip();
            return out.toString();
        }

        synchronized String finish() {
            ByteBuffer in = ByteBuffer.wrap(pending);
            pending = new byte[0];
            CharBuffer out = CharBuffer.allocate(8);
            decoder.decode(in, out, true);
            decoder.flush(out);
            decoder.reset();
            out.flip();
            return out.toString();
        }
    }

    private static String sanitize(String value) {
        if (value == null || value.isBlank()) {
            return "none";
        }
        String sanitized = value.replace('\r', ' ').replace('\n', ' ');
        return sanitized.length() > 160 ? sanitized.substring(0, 160) : sanitized;
    }

}
