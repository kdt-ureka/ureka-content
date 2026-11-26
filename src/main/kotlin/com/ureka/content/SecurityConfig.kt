package com.ureka.content

import com.ureka.common.AccessTokenFilter
import com.ureka.common.ErrorWriter
import com.ureka.common.InternalTokenFilter
import com.ureka.common.urekaDefaults
import com.ureka.common.urekaInternalApi
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpMethod
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.web.SecurityFilterChain

@Configuration
class SecurityConfig {
    @Bean
    fun filterChain(http: HttpSecurity, filter: AccessTokenFilter, internal: InternalTokenFilter, errors: ErrorWriter): SecurityFilterChain = http
        .urekaDefaults(filter, errors)
        .urekaInternalApi(internal)
        .authorizeHttpRequests {
            it.requestMatchers(HttpMethod.GET, "/api/content/v1/catalogs", "/api/content/v1/contents/*", "/api/content/v1/contents/*/similar", "/api/content/v1/search", "/api/content/v1/popular-searches", "/api/content/v1/top-contents", "/api/content/v1/people/*/contents", "/actuator/health", "/actuator/health/**", "/healthz", "/readyz").permitAll()
            // 내부 토큰 필터가 앞에서 확인한다. Ingress에는 여전히 노출하지 않는다.
            it.requestMatchers("/internal/**").permitAll()
            it.requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html", "/scalar").permitAll()
            it.anyRequest().authenticated()
        }
        .build()
}
