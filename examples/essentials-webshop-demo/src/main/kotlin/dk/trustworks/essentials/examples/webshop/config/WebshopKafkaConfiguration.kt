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

package dk.trustworks.essentials.examples.webshop.config

import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.common.serialization.StringSerializer
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.kafka.core.DefaultKafkaProducerFactory
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.core.ProducerFactory
import org.springframework.kafka.support.serializer.JacksonJsonSerializer
import tools.jackson.databind.json.JsonMapper
import java.time.Duration

/**
 * Module-level Kafka wiring for the one thing this application publishes.
 *
 * This is application infrastructure and sits outside the bounded contexts - `shipping` asks for a
 * `KafkaTemplate`, not for a broker configuration.
 *
 * The producer is declared explicitly rather than left to auto-configuration for two reasons: the value
 * serializer has to be JSON rather than the default `StringSerializer`, and the template's type parameters have
 * to be `<String, Any>` so the publisher can inject it without a generics mismatch.
 *
 * Spring for Apache Kafka 4 deprecated its Jackson 2 `JsonSerializer` in favour of [JacksonJsonSerializer],
 * which binds against Jackson 3 - the mapper Spring Boot 4 auto-configures, and the same major Essentials
 * uses to serialize persisted events.
 *
 * The producer's timeouts are shorter than Kafka's defaults (a minute to block, two minutes to deliver), because a
 * message handler waits for the result of each send and the queue delivers its message again after 30 seconds by
 * default.
 */
@Configuration
class WebshopKafkaConfiguration {

    companion object {
        /** The longest `send` itself waits, for instance for the topic's metadata while no broker answers. */
        val MAX_BLOCK: Duration = Duration.ofSeconds(10)

        /** After this the producer gives up on a record the broker has not acknowledged, and fails its send. */
        val DELIVERY_TIMEOUT: Duration = Duration.ofSeconds(10)

        /** One request to the broker; below [DELIVERY_TIMEOUT], so an unanswered one is tried again within it. */
        private val REQUEST_TIMEOUT: Duration = Duration.ofSeconds(4)
    }

    @Bean
    fun webshopProducerFactory(
        @Value("\${spring.kafka.bootstrap-servers}") bootstrapServers: String,
        jsonMapper: JsonMapper
    ): ProducerFactory<String, Any> =
        DefaultKafkaProducerFactory(
            mapOf(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG to bootstrapServers,
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG to StringSerializer::class.java,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG to JacksonJsonSerializer::class.java,
                ProducerConfig.MAX_BLOCK_MS_CONFIG to MAX_BLOCK.toMillis().toInt(),
                ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG to DELIVERY_TIMEOUT.toMillis().toInt(),
                ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG to REQUEST_TIMEOUT.toMillis().toInt()
            ),
            StringSerializer(),
            JacksonJsonSerializer<Any>(jsonMapper)
        )

    @Bean
    fun webshopKafkaTemplate(producerFactory: ProducerFactory<String, Any>): KafkaTemplate<String, Any> =
        KafkaTemplate(producerFactory)
}
