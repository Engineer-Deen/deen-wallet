package com.glr.deenwallet.config;
import org.springframework.context.annotation.Configuration; import org.springframework.web.servlet.config.annotation.*;
/** Intentionally empty. CORS is configured in SecurityConfig.corsConfigurationSource(). */
@Configuration public class GlobalCorsConfig implements WebMvcConfigurer {
    @Override public void addCorsMappings(CorsRegistry r){}
}

