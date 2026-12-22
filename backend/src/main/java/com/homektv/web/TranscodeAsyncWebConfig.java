package com.homektv.web;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.AsyncSupportConfigurer;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.EncodedResourceResolver;
import org.springframework.web.servlet.resource.PathResourceResolver;

import java.time.Duration;

@Configuration(proxyBeanMethods = false)
public class TranscodeAsyncWebConfig implements WebMvcConfigurer {
    @Autowired
    @Qualifier("mediaStreamMvcTaskExecutor")
    private AsyncTaskExecutor mediaStreamMvcTaskExecutor;

    @Override
    public void configureAsyncSupport(AsyncSupportConfigurer configurer) {
        configurer.setTaskExecutor(mediaStreamMvcTaskExecutor);
        configurer.setDefaultTimeout(0L);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new TranscodeAsyncLifecycleInterceptor())
                .addPathPatterns("/api/stream/**");
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        // Vite hashed bundles under /m/assets/ are content-addressed and safe to cache immutably.
        // Serve build-time .gz sidecars directly when accepted to eliminate runtime gzip CPU overhead.
        registry.addResourceHandler("/m/assets/**")
                .addResourceLocations("classpath:/static/m/assets/")
                .setCacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable())
                .resourceChain(true)
                .addResolver(new EncodedResourceResolver())
                .addResolver(new PathResourceResolver());
        // Always revalidate the SPA entry HTML so new releases take effect immediately.
        registry.addResourceHandler("/m/*.html")
                .addResourceLocations("classpath:/static/m/")
                .setCacheControl(CacheControl.noCache());
    }
}
