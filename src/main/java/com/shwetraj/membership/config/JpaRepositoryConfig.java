package com.shwetraj.membership.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FullyQualifiedAnnotationBeanNameGenerator;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

@Configuration
@EnableJpaRepositories(
        basePackages = "com.shwetraj",
        nameGenerator = FullyQualifiedAnnotationBeanNameGenerator.class)
public class JpaRepositoryConfig {
}
