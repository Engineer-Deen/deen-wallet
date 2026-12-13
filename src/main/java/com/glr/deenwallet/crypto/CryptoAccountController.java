package com.glr.deenwallet.crypto;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/** The signed-in customer's crypto virtual accounts (USDT and USDC). Protected by role in SecurityConfig (/api/crypto/** = customers). */
@RestController
@RequestMapping("/api/crypto/accounts")
public class CryptoAccountController {

    private final CryptoAccountService accounts;
    private final CryptoAccountTransferService transfers;
    private final CryptoCashOutService cashOut;

    public CryptoAccountController(CryptoAccountService accounts, CryptoAccountTransferService transfers, CryptoCashOutService cashOut) {
        this.accounts = accounts;
        this.transfers = transfers;
        this.cashOut = cashOut;
    }

    @GetMapping("/cashout/config")
    public ResponseEntity<Map<String, Object>> cashOutConfig() {
        return ResponseEntity.ok(cashOut.config(me()));
    }

    @GetMapping("/cashout/quote")
    public ResponseEntity<Map<String, Object>> cashOutQuote(@RequestParam("amount") String amount) {
        return ResponseEntity.ok(cashOut.quoteView(me(), amount));
    }

    @GetMapping("/cashout/{id}")
    public ResponseEntity<Map<String, Object>> cashOutStatus(@PathVariable UUID id) {
        return ResponseEntity.ok(cashOut.viewById(me(), id));
    }

    @PostMapping("/{asset}/cashout")
    public ResponseEntity<Map<String, Object>> cashOutStart(@PathVariable String asset, @RequestBody CryptoCashOutService.StartRequest body) {
        return ResponseEntity.ok(cashOut.start(me(), asset, body));
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> list() {
        return ResponseEntity.ok(accounts.config(me()));
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@RequestBody CryptoAccountService.CreateRequest body) {
        return ResponseEntity.ok(accounts.createAccount(me(), body));
    }

    @GetMapping("/{asset}")
    public ResponseEntity<Map<String, Object>> one(@PathVariable String asset, @RequestParam(required = false) String chain) {
        return ResponseEntity.ok(accounts.account(me(), asset, chain));
    }

    @PostMapping("/{asset}/address")
    public ResponseEntity<Map<String, Object>> address(@PathVariable String asset, @RequestBody CryptoAccountService.CreateRequest body) {
        return ResponseEntity.ok(accounts.createAddress(me(), asset, body == null ? null : body.getChain()));
    }

    @PostMapping("/{asset}/send")
    public ResponseEntity<Map<String, Object>> send(@PathVariable String asset, @RequestBody CryptoAccountTransferService.SendRequest body) {
        return ResponseEntity.ok(transfers.send(me(), asset, body));
    }

    @PostMapping("/{asset}/withdraw")
    public ResponseEntity<Map<String, Object>> withdraw(@PathVariable String asset, @RequestBody CryptoAccountTransferService.WithdrawRequest body) {
        return ResponseEntity.ok(transfers.withdraw(me(), asset, body));
    }

    private UUID me() {
        String userId = (String) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
        return UUID.fromString(userId);
    }
}
