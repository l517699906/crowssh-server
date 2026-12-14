package com.llf.ai.domain.agent.service.armory.matter.tools.subagent;
import com.llf.ai.domain.agent.service.armory.matter.tools.ssh.*;
import com.llf.ai.domain.agent.service.armory.matter.tools.database.*;
import com.llf.ai.domain.agent.service.armory.matter.tools.subagent.*;
import com.llf.ai.domain.agent.service.armory.matter.tools.execution.*;
import com.llf.ai.domain.agent.service.armory.matter.tools.adapter.*;

import com.google.adk.tools.BaseTool;
import com.google.adk.tools.ToolContext;
import com.google.genai.types.FunctionDeclaration;
import io.reactivex.rxjava3.core.Single;
import java.util.Map;
import java.util.Optional;

/** 子工具入口检查作用域；工具失败不能被模型的成功文本覆盖。 */
public final class SubAgentGuardedTool extends BaseTool {
    private final BaseTool delegate;
    public SubAgentGuardedTool(BaseTool delegate) {
        super(delegate.name(), delegate.description());
        this.delegate = delegate;
    }
    @Override public Optional<FunctionDeclaration> declaration() { return delegate.declaration(); }
    @Override public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext context) {
        return Single.defer(() -> {
            var scope = SubAgentExecutionScope.current();
            boolean ownedScope = false;
            if (scope == null) {
                scope = SubAgentExecutionScope.openFor(context);
                ownedScope = true;
            }
            try {
                scope = SubAgentExecutionScope.require();
            } catch (Throwable failure) {
                if (ownedScope && scope != null) {
                    try {
                        scope.close();
                    } catch (Exception ignored) {
                    }
                }
                return Single.error(failure);
            }
            final var activeScope = scope;
            final boolean closeScope = ownedScope;
            return delegate.runAsync(args, context).doOnSuccess(result -> {
                if ("denied".equals(result.get("status")) || "cancelled".equals(result.get("status"))) activeScope.cancelPlan();
                if (Boolean.FALSE.equals(result.get("success")) || "error".equals(result.get("status")) || "failed".equals(result.get("status"))
                        || "denied".equals(result.get("status")) || "cancelled".equals(result.get("status")))
                    activeScope.markToolFailed();
            }).doOnError(error -> activeScope.markToolFailed())
                    .doFinally(() -> {
                        if (closeScope) {
                            try { activeScope.close(); }
                            catch (Exception ignored) { /* restore path must not mask tool result */ }
                        }
                    });
        });
    }
}
