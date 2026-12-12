package com.glr.deenwallet.agent;

import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import com.glr.deenwallet.wallet.CashOutService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/** DeenWallet Agents: the approved agent's wallet, history, PIN and cash out payments (/api/agent/...). */
@RestController
@RequestMapping("/api/agent")
public class AgentWalletController {

    public record PayIn(String code, String pin) { }
    public record PinIn(String code, String newPin) { }
    public record PinCheckIn(String pin) { }
    public record CashInIn(String to, java.math.BigDecimal amount, String pin, String requestId) { }
    public record WithdrawIn(String method, String providerId, String destination, java.math.BigDecimal amount, String pin) { }

    private final AgentWalletService wallet;
    private final CashOutService cashOut;
    private final UserRepository users;

    public AgentWalletController(AgentWalletService wallet, CashOutService cashOut, UserRepository users) {
        this.wallet = wallet;
        this.cashOut = cashOut;
        this.users = users;
    }

    @GetMapping("/wallet")
    public ResponseEntity<Map<String, Object>> wallet() {
        return ResponseEntity.ok(wallet.wallet(me().getId()));
    }

    @GetMapping("/history")
    public ResponseEntity<Map<String, Object>> history(@RequestParam(name = "page", defaultValue = "0") int page) {
        return ResponseEntity.ok(wallet.history(me().getId(), page));
    }

    @PostMapping("/pin/code")
    public ResponseEntity<Map<String, Boolean>> pinCode() {
        wallet.sendPinCode(me().getId());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @PostMapping("/pin/reset")
    public ResponseEntity<Map<String, Boolean>> pin(@RequestBody PinIn r) {
        wallet.setPin(me().getId(), r.code(), r.newPin());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @PostMapping("/pin/verify")
    public ResponseEntity<Map<String, Boolean>> pinVerify(@RequestBody PinCheckIn r) {
        wallet.checkPin(me().getId(), r.pin());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @GetMapping("/cashin/lookup")
    public ResponseEntity<com.glr.deenwallet.wallet.WalletService.CustomerTarget> cashInLookup(@RequestParam("to") String to) {
        return ResponseEntity.ok(wallet.cashInLookup(me().getId(), to));
    }

    @GetMapping("/cashin/quote")
    public ResponseEntity<com.glr.deenwallet.wallet.WalletService.CashInQuote> cashInQuote(@RequestParam("amount") java.math.BigDecimal amount) {
        return ResponseEntity.ok(wallet.cashInQuote(me().getId(), amount));
    }

    @PostMapping("/cashin")
    public ResponseEntity<Map<String, Object>> cashIn(@RequestBody CashInIn r) {
        return ResponseEntity.ok(wallet.cashIn(me().getId(), r.to(), r.amount(), r.pin(), r.requestId()));
    }

    @GetMapping("/withdraw/options")
    public ResponseEntity<com.glr.deenwallet.wallet.WalletService.Options> withdrawOptions() {
        return ResponseEntity.ok(wallet.withdrawOptions(me().getId()));
    }

    @GetMapping("/withdraw/lookup")
    public ResponseEntity<com.glr.deenwallet.wallet.WalletService.Lookup> withdrawLookup(@RequestParam("method") String method,
            @RequestParam("providerId") String providerId, @RequestParam("destination") String destination) {
        return ResponseEntity.ok(wallet.withdrawLookup(me().getId(), method, providerId, destination));
    }

    @GetMapping("/withdraw/detect")
    public ResponseEntity<com.glr.deenwallet.wallet.WalletService.Detect> detect(@RequestParam("phone") String phone) {
        return ResponseEntity.ok(wallet.detect(me().getId(), phone));
    }

    @PostMapping("/withdraw")
    public ResponseEntity<Map<String, Object>> withdraw(@RequestBody WithdrawIn r) {
        return ResponseEntity.ok(wallet.withdraw(me().getId(), r.method(), r.providerId(), r.destination(), r.amount(), r.pin()));
    }

    @GetMapping("/cashout/lookup")
    public ResponseEntity<CashOutService.Lookup> lookup(@RequestParam("code") String code) {
        return ResponseEntity.ok(cashOut.lookup(me(), code));
    }

    @PostMapping("/cashout/pay")
    public ResponseEntity<CashOutService.Paid> pay(@RequestBody PayIn r) {
        return ResponseEntity.ok(cashOut.pay(me(), r.code(), r.pin()));
    }

    private User me() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || !a.isAuthenticated()) throw new SecurityException("Not authenticated");
        User u = users.findById(UUID.fromString(String.valueOf(a.getPrincipal()))).orElseThrow(() -> new SecurityException("User not found"));
        if (!"AGENT".equals(u.getRole()) || !u.isActive()) throw new SecurityException("Access denied");
        return u;
    }
}
