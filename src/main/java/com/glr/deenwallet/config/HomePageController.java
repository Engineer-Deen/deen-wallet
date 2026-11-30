package com.glr.deenwallet.config;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * Shows the public landing page (welcome.html) at "/". This replaces Spring Boot's
 * default welcome page, so first-time visitors see an introduction to DeenWallet
 * instead of the app shell. /index.html is still served at its own path for the
 * app shell that customers reach after login.
 */
@Controller
public class HomePageController {

    @GetMapping("/")
    public String welcome() {
        return "forward:/welcome.html";
    }
}
