package com.shwetraj.membership.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Contact;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.info.License;
import io.swagger.v3.oas.models.servers.Server;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

/**
 * Swagger/OpenAPI configuration for comprehensive API documentation
 * 
 * Provides detailed API documentation with proper schemas, examples,
 * and error response documentation for interviewer review.
 * 
 * Implemented by Shwet Raj
 */
@Configuration
public class SwaggerConfig {

    /** Overridable via {@code app.swagger.local-url} in application.properties or environment. */
    @Value("${app.swagger.local-url:http://localhost:8080}")
    private String localServerUrl;

    @Bean
    public OpenAPI customOpenAPI() {
        return new OpenAPI()
            .info(new Info()
                .title("Payments and Ledger Engine API")
                .version("1.0.0")
                .description("""
                    Comprehensive membership management system for Payments and Ledger Engine.
                    
                    This API provides complete membership lifecycle management including:
                    • Plan discovery and comparison
                    • User subscription management  
                    • Tier-based benefits system
                    • Subscription lifecycle tracking
                    • Analytics and reporting
                    
                    **Key Features:**
                    - Flexible tier + duration combinations (Silver/Gold/Platinum × Monthly/Quarterly/Yearly)
                    - Complete subscription CRUD operations with proper validation
                    - User-centric subscription management endpoints
                    - Comprehensive plan discovery APIs
                    - Real-time subscription status tracking
                    - Proper error handling with meaningful error codes
                    
                    **Built for production with:**
                    - Input validation and sanitization
                    - Proper HTTP status codes
                    - Comprehensive error responses
                    - Swagger documentation with examples
                    - Clean architecture patterns
                    
                    Developed by Shwet Raj for Payments and Ledger Engine interview process.
                    """)
                .contact(new Contact()
                    .name("Shwet Raj")
                    .email("ishwetraj2@gmail.com")
                    .url("https://github.com/ishwetraj17/payments-and-ledger-engine"))
                .license(new License()
                    .name("MIT License")
                    .url("https://opensource.org/licenses/MIT")))
            .servers(List.of(
                new Server()
                    .url(localServerUrl)
                    .description("Development Server"),
                new Server()
                    .url("https://api.example.com")
                    .description("Production Server (Future)")
            ));
    }
}
