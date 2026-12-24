package com.glr.deenwallet.pawapay;

import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

/** "Receive from Abroad" for customers: their permanent link and the payments made to it. Needs completed KYC to make the link. */
@RestController
@RequestMapping("/api/abroad")
@RequiredArgsConstructor
public class AbroadUserController {

    private final AbroadService service;

    @GetMapping
    public ResponseEntity<Map<String, Object>> overview() {
        return ResponseEntity.ok(service.userOverview(uid()));
    }

    private static UUID uid() {
        return UUID.fromString((String) SecurityContextHolder.getContext().getAuthentication().getPrincipal());
    }
}
