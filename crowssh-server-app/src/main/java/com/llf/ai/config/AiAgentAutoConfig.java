package com.llf.ai.config;

import com.llf.ai.domain.agent.model.valobj.properties.AiAgentAutoConfigProperties;
import com.llf.ai.domain.agent.service.IArmoryService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;

@Slf4j
@Configuration
@EnableConfigurationProperties(AiAgentAutoConfigProperties.class)
public class AiAgentAutoConfig implements ApplicationListener<ApplicationReadyEvent> {

    @Resource
    private AiAgentAutoConfigProperties aiAgentAutoConfigProperties;

    @Resource
    private IArmoryService armoryService;

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        try {
            int agentCount = aiAgentAutoConfigProperties.getTables() == null
                    ? 0
                    : aiAgentAutoConfigProperties.getTables().size();
            log.info("Ai Agent 智能体装配，配置数量: {}", agentCount);
            if (agentCount == 0) {
                return;
            }
            armoryService.acceptArmoryAgents(new ArrayList<>(aiAgentAutoConfigProperties.getTables().values()));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

}
