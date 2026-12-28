package com.glr.deenwallet.agent;

import com.glr.deenwallet.agent.BusinessDepositService.ApiException;
import com.glr.deenwallet.config.ApiKeyFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The DeenWallet Partner API (/v1). Authenticated by an API key (see ApiKeyFilter). Errors look like {"error": {"code", "message"}}. */
@RestController
@RequestMapping("/v1")
public class PartnerApiController {

    private static final Logger log = LoggerFactory.getLogger(PartnerApiController.class);

    public record DepositIn(BigDecimal amount, String reference, String description, String customerName, Integer expiresInMinutes) { }

    private final BusinessDepositService deposits;

    public PartnerApiController(BusinessDepositService deposits) {
        this.deposits = deposits;
    }

    @PostMapping("/deposits")
    public ResponseEntity<Map<String, Object>> create(@RequestBody(required = false) DepositIn in, HttpServletRequest req) {
        if (in == null) throw new ApiException(400, "invalid_request", "Send a JSON body with amount and reference.");
        BusinessDepositService.Result r = deposits.create(userId(req), in.amount(), in.reference(), in.description(), in.customerName(), in.expiresInMinutes(), live(req));
        return ResponseEntity.status(r.created() ? HttpStatus.CREATED : HttpStatus.OK).body(r.deposit());
    }

    @GetMapping("/deposits/{id}")
    public Map<String, Object> one(@PathVariable String id, HttpServletRequest req) {
        return deposits.get(userId(req), id, live(req));
    }

    @GetMapping("/deposits")
    public Map<String, Object> list(@RequestParam(required = false) String reference, @RequestParam(defaultValue = "20") int limit, HttpServletRequest req) {
        List<Map<String, Object>> rows = deposits.recent(userId(req), reference, limit, live(req));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("data", rows);
        return m;
    }

    @GetMapping("/balance")
    public Map<String, Object> balance(HttpServletRequest req) {
        return deposits.balance(userId(req), live(req));
    }

    /** Finishes a test deposit. Test keys only. */
    @PostMapping("/test/deposits/{id}/complete")
    public Map<String, Object> completeTest(@PathVariable String id, HttpServletRequest req) {
        if (live(req)) throw new ApiException(403, "test_key_required", "This call works only with a test key (dw_test_...).");
        return deposits.completeTest(userId(req), id);
    }

    private static boolean live(HttpServletRequest req) {
        return !(req.getAttribute(ApiKeyFilter.ATTR) instanceof BusinessApiKeyService.Auth auth) || auth.live();
    }

    private static UUID userId(HttpServletRequest req) {
        Object a = req.getAttribute(ApiKeyFilter.ATTR);
        if (!(a instanceof BusinessApiKeyService.Auth auth)) throw new ApiException(401, "invalid_api_key", "The API key is missing or not valid.");
        return auth.userId();
    }

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Map<String, Object>> api(ApiException e) {
        return ResponseEntity.status(e.status()).body(error(e.code(), e.getMessage()));
    }

    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> badBody(Exception e) {
        return ResponseEntity.badRequest().body(error("invalid_request", "The request body is not valid JSON."));
    }

    @ExceptionHandler(org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, Object>> badArg(Exception e) {
        return ResponseEntity.badRequest().body(error("invalid_request", "A parameter has the wrong type."));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> other(Exception e) {
        log.error("Partner API error", e);
        return ResponseEntity.status(500).body(error("server_error", "Something went wrong on our side. Please try again."));
    }

    private static Map<String, Object> error(String code, String message) {
        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("code", code);
        inner.put("message", message);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("error", inner);
        return m;
    }
}
