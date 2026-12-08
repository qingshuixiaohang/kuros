package com.kuros.kurosgateway;

import com.kuros.kurosgateway.ratelimit.EdgeRateLimitProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/** kuros-gateway：微服务统一入口，负责路由转发、CORS 预检和边缘限流。 */
@SpringBootApplication
@EnableConfigurationProperties(EdgeRateLimitProperties.class)
public class KurosGatewayApplication {

    public static void main(String[] args) {
        SpringApplication.run(KurosGatewayApplication.class, args);
    }

}
