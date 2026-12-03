package com.projectardor.platform.model.connection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;

import com.projectardor.assistant.execution.service.AgentModelCatalogService;
import com.projectardor.assistant.execution.service.AgentModelDescriptionService;
import com.projectardor.assistant.execution.web.AgentModelCatalogController;
import com.projectardor.platform.model.connection.repository.ModelConnectionStore;
import com.projectardor.platform.model.connection.service.CodexOAuthService;
import com.projectardor.platform.model.connection.service.ModelConnectionGrantService;
import com.projectardor.platform.model.connection.service.ModelConnectionService;
import com.projectardor.platform.model.connection.web.ModelConnectionController;
import com.projectardor.platform.model.llm.security.ApiKeyCipher;
import com.projectardor.platform.model.llm.service.LocalBridgeUsageService;

/**
 * The beans of this feature have to be creatable by Spring. A second constructor without
 * {@code @Autowired} makes the container look for a default one and the application refuses to
 * start, which no unit test would notice.
 */
class ModelConnectionWiringTests {

    @Test
    void everyBeanOfThisFeatureIsCreatableBySpring() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(AgentModelCatalogService.class, () -> mock(AgentModelCatalogService.class));
            context.registerBean(AgentModelDescriptionService.class, () -> mock(AgentModelDescriptionService.class));
            context.registerBean(LocalBridgeUsageService.class, () -> mock(LocalBridgeUsageService.class));
            context.registerBean(ModelConnectionStore.class, () -> mock(ModelConnectionStore.class));
            context.registerBean(CodexOAuthService.class, () -> mock(CodexOAuthService.class));
            context.registerBean(ModelConnectionGrantService.class, () -> mock(ModelConnectionGrantService.class));
            context.registerBean(ApiKeyCipher.class, () -> mock(ApiKeyCipher.class));
            context.registerBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class));
            context.registerBean(tools.jackson.databind.ObjectMapper.class,
                    () -> new tools.jackson.databind.ObjectMapper());
            // The real bean, so the container has to resolve its constructor.
            context.registerBean(ModelConnectionService.class);
            context.registerBean(AgentModelCatalogController.class);
            context.registerBean(ModelConnectionController.class);
            context.refresh();

            assertThat(context.getBean(AgentModelCatalogController.class)).isNotNull();
            assertThat(context.getBean(ModelConnectionController.class)).isNotNull();
            assertThat(context.getBean(ModelConnectionService.class)).isNotNull();
        }
    }
}
