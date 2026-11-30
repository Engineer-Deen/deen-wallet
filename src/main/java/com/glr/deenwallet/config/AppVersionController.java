package com.glr.deenwallet.config;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;

/** Public endpoint that reports the running release id and build commit, so the apps and operators can tell which build is live. */
@RestController
@RequestMapping("/api/app")
@RequiredArgsConstructor
public class AppVersionController {

    @Value("${app.release-id}")
    private String releaseId;

    private final String buildCommit = loadBuildCommit();

    @GetMapping("/version")
    public ResponseEntity<Map<String, String>> version() {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(Map.of(
                        "releaseId", releaseId,
                        // Written at build time from the git commit of this jar.
                        // "unknown" means the file is missing, for example a local build.
                        "buildCommit", buildCommit
                ));
    }

    private static String loadBuildCommit() {
        try {
            ClassPathResource resource = new ClassPathResource("build-commit.txt");
            if (!resource.exists()) return "unknown";
            return Files.readString(resource.getFile().toPath(), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return "unknown";
        }
    }
}