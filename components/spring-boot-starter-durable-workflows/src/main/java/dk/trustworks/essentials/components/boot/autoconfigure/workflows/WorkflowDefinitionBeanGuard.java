/*
 * Copyright 2021-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dk.trustworks.essentials.components.boot.autoconfigure.workflows;

import dk.trustworks.essentials.components.workflows.WorkflowDefinition;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.*;

import java.util.ArrayList;

/**
 * Refuses a {@link WorkflowDefinition} declared as a Spring bean (registration layer 1). A bean can have services
 * injected, and a definition must decide from its history alone; definitions are registered by class through
 * {@code essentials.workflows.definitions} or a {@link WorkflowDefinitionRegistrar} instead. Runs before any bean is
 * created, so the context fails at once, naming every such bean.
 */
public final class WorkflowDefinitionBeanGuard implements BeanFactoryPostProcessor {
    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) throws BeansException {
        var problems = new ArrayList<String>();
        for (var name : beanFactory.getBeanDefinitionNames()) {
            Class<?> type;
            try {
                type = beanFactory.getType(name, false);
            } catch (RuntimeException | LinkageError e) {
                continue;
            }
            var problem = problemOf(name, type);
            if (problem != null) {
                problems.add(problem);
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException(String.join(System.lineSeparator(), problems));
        }
    }

    static String problemOf(String name, Class<?> type) {
        if (type == null || !WorkflowDefinition.class.isAssignableFrom(type)) {
            return null;
        }
        return "Bean '" + name + "' (" + type.getName() + ") is a WorkflowDefinition. Workflow definitions must not be Spring beans, because a bean " +
                "can have services injected and a definition decides from its history alone. Remove the bean and register the class in " +
                "essentials.workflows.definitions, or register it from a WorkflowDefinitionRegistrar @Bean.";
    }
}
