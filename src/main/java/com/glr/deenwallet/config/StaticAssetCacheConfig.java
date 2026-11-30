package com.glr.deenwallet.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.time.Duration;

/**
 * Lets browsers and the Android app keep logos and icons for 7 days instead of downloading
 * them again on every visit, so they appear instantly after the first load.
 *
 * Only images are cached this long. Pages and scripts (index.html, auth.html, *.js) keep their
 * normal behaviour, so app updates still reach users right away.
 *
 * A logo replaced under the same file name can keep showing the old picture for up to
 * 7 days, so a new picture should be given a new file name.
 */
@Configuration
public class StaticAssetCacheConfig implements WebMvcConfigurer {

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        CacheControl sevenDays = CacheControl.maxAge(Duration.ofDays(7)).cachePublic();

        // /assets/** holds only PNG images (app logo, icons, bank-logos/, provider-logos/).
        registry.addResourceHandler("/assets/**")
                .addResourceLocations("classpath:/static/assets/")
                .setCacheControl(sevenDays);

        // Pages, scripts and styles at the top level (index.html, admin.html, *.js, *.css).
        // Phones and the apps check for a newer copy on every open (max-age=0 + must-revalidate).
        // Cloudflare may keep one copy for 5 minutes (s-maxage), so most opens never reach the server.
        // After a deploy, purging the Cloudflare cache makes the new version appear immediately.
        CacheControl edgeFiveMinutes = CacheControl.maxAge(Duration.ZERO).mustRevalidate().cachePublic().sMaxAge(Duration.ofMinutes(5));
        registry.addResourceHandler("/*.html", "/*.js", "/*.css")
                .addResourceLocations("classpath:/static/")
                .setCacheControl(edgeFiveMinutes);

        // The DeenWallet logo now lives in /assets/brand-logos/. These three old addresses still work, so a page that a phone or
        // Cloudflare saved before the move keeps showing the logo.
        registry.addResourceHandler("/deenwallet-logo.png", "/deenwallet-logo-sm.png", "/deenwallet-logo-md.png")
                .addResourceLocations("classpath:/static/assets/brand-logos/")
                .setCacheControl(sevenDays);
    }
}
