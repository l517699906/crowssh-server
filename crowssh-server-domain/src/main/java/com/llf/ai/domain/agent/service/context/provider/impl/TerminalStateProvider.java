package com.llf.ai.domain.agent.service.context.provider.impl;

import com.llf.ai.domain.agent.service.context.provider.ContextProvider;
import com.llf.ai.domain.ssh.service.ISshTerminalService;
import org.springframework.stereotype.Component;

import jakarta.annotation.Resource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 终端状态上下文提供者（order=10，最先执行）
 * <p>
 * 功能：通过 SSH 终端实时采集远程服务器的环境信息（OS/用户/工作目录），
 * 让模型"知道自己在哪台机器上操作"。该逻辑从 PromptService 下沉至此。
 * <p>
 * 运行过程：
 * <pre>
 *   provide(sessionId, ownerId, terminalSessionId, history)
 *        |
 *        | terminalSessionId 为空 ? --> 返回空 Map（无终端则不采集）
 *        v
 *   safeExec(ownerId, terminalSessionId, cmd)  逐条执行采集命令
 *        |
 *        +-- "uname -srm"  --> osInfo          （操作系统/架构）
 *        +-- "whoami"      --> currentUser     （当前登录用户）
 *        +-- "pwd"         --> currentDirectory（当前工作目录）
 *        |
 *        v
 *   Map{osInfo, currentUser, currentDirectory}
 *        |
 *        v
 *   ChatContextService 合并 --> PromptContextVO --> 消息前缀 [系统环境]
 * </pre>
 * 容错设计：每条命令独立 try-catch（safeExec），单条失败仅该字段留空，
 * 环境采集是"锦上添花"，绝不阻断主流程。
 *
 * @author llf
 */
@Component
public class TerminalStateProvider implements ContextProvider {

    public static final String COMBINED_PROBE_COMMAND =
            "printf '%s\\n%s\\n%s\\n' \"$(uname -srm)\" \"$(whoami)\" \"$(pwd)\"";
    private static final long CACHE_TTL_MILLIS = 60_000L;
    private static final int MAX_CACHE_ENTRIES = 1_000;

    private record CachedState(String osInfo, String currentUser, String currentDirectory, long expiresAtMillis) {
    }

    private final Map<String, CachedState> cache = new ConcurrentHashMap<>();

    @Resource
    private ISshTerminalService sshTerminalService;

    @Override
    public String getName() {
        return "terminal-state";
    }

    @Override
    public int getOrder() {
        return 10;
    }

    @Override
    public boolean enabled() {
        return true;
    }

    /**
     * 提供终端环境信息上下文。
     * <p>
     * 实时采集远程服务器的 OS 信息、当前用户、工作目录。
     * <p>
     * 案例：
     * <pre>
     *   terminalSessionId = "ssh-session-001"
     *
     *   执行命令：
     *   - uname -srm → "Linux 5.15.0-91-generic x86_64"
     *   - whoami → "root"
     *   - pwd → "/var/log/nginx"
     *
     *   返回：
     *   {
     *     osInfo="Linux 5.15.0-91-generic x86_64",
     *     currentUser="root",
     *     currentDirectory="/var/log/nginx"
     *   }
     * </pre>
     * <p>
     * 容错：单条命令失败仅该字段留空，不影响其他字段。
     */
    @Override
    public Map<String, Object> provide(String sessionId, String ownerId, String terminalSessionId,
                                       List<Map<String, Object>> messageHistory) {
        Map<String, Object> result = new HashMap<>();

        if (ownerId == null || ownerId.isBlank()
                || terminalSessionId == null || terminalSessionId.isBlank()) {
            return result;
        }

        long now = System.currentTimeMillis();
        String cacheKey = ownerId + ":" + terminalSessionId;
        CachedState cached = cache.get(cacheKey);
        if (cached != null && cached.expiresAtMillis() > now) {
            result.put("osInfo", cached.osInfo());
            result.put("currentUser", cached.currentUser());
            result.put("currentDirectory", cached.currentDirectory());
            return result;
        }

        String raw = safeExec(ownerId, terminalSessionId, COMBINED_PROBE_COMMAND);
        String osInfo = "";
        String user = "";
        String pwd = "";
        if (!raw.isEmpty()) {
            String[] lines = raw.split("\\R", -1);
            osInfo = lines.length > 0 ? lines[0].trim() : "";
            user = lines.length > 1 ? lines[1].trim() : "";
            pwd = lines.length > 2 ? lines[2].trim() : "";
        }

        if (cache.size() >= MAX_CACHE_ENTRIES) {
            cache.entrySet().removeIf(entry -> entry.getValue().expiresAtMillis() <= now);
        }
        cache.put(cacheKey, new CachedState(osInfo, user, pwd, now + CACHE_TTL_MILLIS));

        result.put("osInfo", osInfo);
        result.put("currentUser", user);
        result.put("currentDirectory", pwd);
        return result;
    }

    public void evict(String ownerId, String terminalSessionId) {
        if (ownerId != null && terminalSessionId != null) {
            cache.remove(ownerId + ":" + terminalSessionId);
        }
    }

    private String safeExec(String ownerId, String terminalSessionId, String cmd) {
        try {
            String res = sshTerminalService.executeCommand(ownerId, terminalSessionId, cmd);
            return res != null ? res.trim() : "";
        } catch (Exception e) {
            return "";
        }
    }
}
