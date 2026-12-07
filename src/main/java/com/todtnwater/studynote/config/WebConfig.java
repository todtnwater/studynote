package com.todtnwater.studynote.config;

import java.util.concurrent.TimeUnit;

import org.springframework.context.annotation.Configuration;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 정적 파일 캐시 설정.
 * - /vendor (Toast UI 3.2.2): 버전이 고정이라 1년 캐시. 한 번 받으면 다시 안 받는다.
 * - /js, /css (우리 코드): 배포하면 바뀌므로 매번 "바뀌었는지"만 확인하고, 안 바뀌었으면 304로 끝난다.
 * Spring Security는 Cache-Control이 이미 있으면 no-store를 덮어쓰지 않는다.
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/vendor/**")
                .addResourceLocations("classpath:/static/vendor/")
                .setCacheControl(CacheControl.maxAge(365, TimeUnit.DAYS).cachePublic());
        registry.addResourceHandler("/js/**")
                .addResourceLocations("classpath:/static/js/")
                .setCacheControl(CacheControl.noCache());
        registry.addResourceHandler("/css/**")
                .addResourceLocations("classpath:/static/css/")
                .setCacheControl(CacheControl.noCache());
    }
}
