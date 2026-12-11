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
    public record PinIn(String password, String oldPin, String newPin) { }
    public record WithdrawIn(String providerId, String destination, java.math.BigDecimal amount, String pin) { }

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

    @PostMapping("/pin")
    public ResponseEntity<Map<String, Boolean>> pin(@RequestBody PinIn r) {
        wallet.setPin(me().getId(), r.password(), r.oldPin(), r.newPin());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @GetMapping("/withdraw/detect")
    public ResponseEntity<com.glr.deenwallet.wallet.WalletService.Detect> detect(@RequestParam("phone") String phone) {
        return ResponseEntity.ok(wallet.detect(me().getId(), phone));
    }

    @PostMapping("/withdraw")
    public ResponseEntity<Map<String, Object>> withdraw(@RequestBody WithdrawIn r) {
        return ResponseEntity.ok(wallet.withdraw(me().getId(), r.providerId(), r.destination(), r.amount(), r.pin()));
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
