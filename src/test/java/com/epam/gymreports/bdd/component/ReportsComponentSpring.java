package com.epam.gymreports.bdd.component;

import com.epam.gymreports.messaging.ClassicBroker;
import io.cucumber.spring.CucumberContextConfiguration;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MongoDBContainer;

@CucumberContextConfiguration
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "gym.integrations.mongodb.enabled=true",
        "gym.integrations.activemq.enabled=true",
        "spring.data.mongodb.auto-index-creation=true",
        "spring.jms.listener.concurrency=1",
        "spring.jms.listener.max-concurrency=1",
        "gym.reports.http.enabled=false"
})
@ActiveProfiles("integration")
@Import(ReportsComponentSpring.Containers.class)
public class ReportsComponentSpring {

    @TestConfiguration(proxyBeanMethods = false)
    static class Containers {

        @Bean(initMethod = "start", destroyMethod = "stop")
        GenericContainer<?> reportsComponentBroker() {
            return ClassicBroker.container();
        }

        @Bean(initMethod = "start", destroyMethod = "stop")
        MongoDBContainer reportsComponentMongo() {
            return new MongoDBContainer("mongo:8.0");
        }

        @Bean
        DynamicPropertyRegistrar reportsComponentProperties(
                @Qualifier("reportsComponentBroker") GenericContainer<?> broker, MongoDBContainer mongo) {
            return registry -> {
                registry.add("spring.data.mongodb.uri", mongo::getReplicaSetUrl);
                ClassicBroker.registerReportsProperties(registry, broker);
            };
        }
    }
}
