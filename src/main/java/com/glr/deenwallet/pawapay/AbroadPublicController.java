package com.glr.deenwallet.pawapay;

import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

/** The public side of Receive from Abroad: the page people open (/r/{slug}) and the three calls it makes. No sign-in; limited per IP by RateLimitFilter. */
@Controller
@RequiredArgsConstructor
public class AbroadPublicController {

    private final AbroadService service;

    @GetMapping("/r/{slug}")
    public String page(@PathVariable String slug) {
        return "forward:/abroad.html";
    }

    @GetMapping("/api/public/abroad/{slug}")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> view(@PathVariable String slug) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.publicView(slug));
    }

    @PostMapping("/api/public/abroad/{slug}/start")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> start(@PathVariable String slug, @RequestBody AbroadService.StartRequest body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.start(slug, body));
    }

    @GetMapping("/api/public/abroad/{slug}/status/{paymentId}")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> status(@PathVariable String slug, @PathVariable UUID paymentId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.publicStatus(slug, paymentId));
    }
}
