package com.llf.ai.domain.agent.service.armory.matter.tools.execution;
import com.llf.ai.domain.agent.service.armory.matter.tools.ssh.*;
import com.llf.ai.domain.agent.service.armory.matter.tools.database.*;
import com.llf.ai.domain.agent.service.armory.matter.tools.subagent.*;
import com.llf.ai.domain.agent.service.armory.matter.tools.execution.*;
import com.llf.ai.domain.agent.service.armory.matter.tools.adapter.*;

import lombok.extern.slf4j.Slf4j;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * 按 AI 会话隔离工具执行观察器。
 */
@Slf4j
public final class ToolExecutionObserverRegistry {

    private static final Map<String, CopyOnWriteArraySet<Observer>> OBSERVERS =
            new ConcurrentHashMap<>();
    private static final Map<String, CopyOnWriteArraySet<Observer>> APPROVAL_OBSERVERS =
            new ConcurrentHashMap<>();
    private static final Map<String, CopyOnWriteArraySet<Observer>> DB_APPROVAL_OBSERVERS = new ConcurrentHashMap<>();

    public static void registerDbApprovalObserver(String agentSessionId, Observer observer) {
        register(agentSessionId, observer);
        if (agentSessionId != null && !agentSessionId.isBlank() && observer != null) {
            DB_APPROVAL_OBSERVERS.compute(agentSessionId, (key, set) -> {
                CopyOnWriteArraySet<Observer> target = set != null ? set : new CopyOnWriteArraySet<>();
                target.add(observer);
                return target;
            });
        }
    }

    public static boolean hasDbApprovalObserver(String agentSessionId) {
        var observers = agentSessionId == null ? null : DB_APPROVAL_OBSERVERS.get(agentSessionId);
        return observers != null && !observers.isEmpty();
    }

    private ToolExecutionObserverRegistry() {
    }

    public static void register(String agentSessionId, Observer observer) {
        if (agentSessionId != null && !agentSessionId.isBlank() && observer != null) {
            OBSERVERS.compute(agentSessionId, (key, set) -> {
                CopyOnWriteArraySet<Observer> target = set != null ? set : new CopyOnWriteArraySet<>();
                target.add(observer);
                return target;
            });
        }
    }

    public static void registerApprovalObserver(String agentSessionId, Observer observer) {
        register(agentSessionId, observer);
        if (agentSessionId != null && !agentSessionId.isBlank() && observer != null) {
            APPROVAL_OBSERVERS.compute(agentSessionId, (key, set) -> {
                CopyOnWriteArraySet<Observer> target = set != null ? set : new CopyOnWriteArraySet<>();
                target.add(observer);
                return target;
            });
        }
    }

    public static void unregister(String agentSessionId, Observer observer) {
        if (agentSessionId != null && !agentSessionId.isBlank() && observer != null) {
            removeObserver(DB_APPROVAL_OBSERVERS, agentSessionId, observer);
            removeObserver(OBSERVERS, agentSessionId, observer);
            removeObserver(APPROVAL_OBSERVERS, agentSessionId, observer);
        }
    }

    private static void removeObserver(
            Map<String, CopyOnWriteArraySet<Observer>> registry,
            String agentSessionId,
            Observer observer) {
        registry.computeIfPresent(agentSessionId, (key, set) -> {
            set.remove(observer);
            return set.isEmpty() ? null : set;
        });
    }

    public static boolean hasApprovalObserver(String agentSessionId) {
        CopyOnWriteArraySet<Observer> observers = APPROVAL_OBSERVERS.get(agentSessionId);
        return observers != null && !observers.isEmpty();
    }

    public static void publish(String agentSessionId, ToolExecutionEvent event) {
        CopyOnWriteArraySet<Observer> observers = agentSessionId == null
                ? null : OBSERVERS.get(agentSessionId);
        if (observers == null || observers.isEmpty()) {
            return;
        }
        for (Observer observer : observers) {
            try {
                observer.onExecutionEvent(event);
            } catch (Exception e) {
                log.warn("工具执行状态通知失败: toolCallId={}, exceptionType={}",
                        event.getToolCallId(), e.getClass().getName());
            }
        }
    }

    @FunctionalInterface
    public interface Observer {
        void onExecutionEvent(ToolExecutionEvent event);
    }
}
