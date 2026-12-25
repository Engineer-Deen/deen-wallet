package com.glr.deenwallet.agent;

import com.glr.deenwallet.auth.RefreshToken;
import com.glr.deenwallet.auth.RefreshTokenRepository;
import com.glr.deenwallet.config.JwtService;
import com.glr.deenwallet.kyc.KycCrypto;
import com.glr.deenwallet.otp.OtpService;
import com.glr.deenwallet.user.AccountNumberGenerator;
import com.glr.deenwallet.user.PersonName;
import com.glr.deenwallet.notification.AdminAlertService;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * DeenWallet Agents: sign-up, email confirmation and sign-in of agents (users with role AGENT).
 * An agent registers with personal details, shop details, an ID document and photos (front, back and a selfie holding the ID).
 * The application waits as PENDING until an admin approves it. Photos and the ID number are stored encrypted.
 */
@Service
public class AgentService {

    private static final Logger log = LoggerFactory.getLogger(AgentService.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    static final int MAX_IMAGE_BYTES = 700_000;
    static final int MIN_IMAGE_BYTES = 3_000;
    private static final Set<String> ID_TYPES = Set.of("NATIONAL_ID", "DRIVERS_LICENCE", "PASSPORT", "VOTER_ID");
    private static final int MAX_FAILS = 5;
    private static final long LOCK_MINUTES = 15;

    public record RegisterIn(String fullName, String phone, String email, String shopName, String address, String city,
                             String idType, String idNumber, String idFront, String idBack, String selfie) { }

    public record LoginOut(String accessToken, String refreshToken, String firstName, String role, String status) { }

    @PersistenceContext
    private EntityManager em;

    private final TransactionTemplate tx;
    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final KycCrypto crypto;
    private final OtpService otp;
    private final AccountNumberGenerator accountNumbers;
    private final JwtService jwt;
    private final RefreshTokenRepository refreshTokens;
    private final AdminAlertService adminAlerts;

    public AgentService(TransactionTemplate tx, UserRepository users, PasswordEncoder encoder, KycCrypto crypto, OtpService otp,
                        AccountNumberGenerator accountNumbers, JwtService jwt, RefreshTokenRepository refreshTokens, AdminAlertService adminAlerts) {
        this.tx = tx;
        this.users = users;
        this.encoder = encoder;
        this.crypto = crypto;
        this.otp = otp;
        this.accountNumbers = accountNumbers;
        this.jwt = jwt;
        this.refreshTokens = refreshTokens;
        this.adminAlerts = adminAlerts;
    }

    // ---------- registration

    public void register(RegisterIn r) {
        if (!crypto.isConfigured()) throw new IllegalStateException("Agent registration is not available right now. Please try again later.");
        String email = clean(r.email()).toLowerCase(Locale.ROOT);
        if (!email.matches("^[^@\\s<>]+@[^@\\s<>]+\\.[^@\\s<>]+$") || email.length() > 150) throw new IllegalArgumentException("Enter a valid email address.");
        String phone = clean(r.phone());
        if (!phone.matches("^\\+232\\d{8}$")) throw new IllegalArgumentException("Phone must be in the format +232XXXXXXXX.");
        String fullName = PersonName.require(r.fullName());
        if (fullName.length() > 100 || fullName.contains("<") || fullName.contains(">")) throw new IllegalArgumentException("Enter a valid full name.");
        // Agents sign in with a code sent to their email. The account table still needs a password value, so a random one nobody
        // knows is stored (64 characters, under the 72-byte limit of the hash).
        String password = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
        String shop = text(r.shopName(), "shop or business name", 2, 120);
        String address = text(r.address(), "address", 4, 250);
        String city = text(r.city(), "city or town", 2, 80);
        String idType = clean(r.idType()).toUpperCase(Locale.ROOT);
        if (!ID_TYPES.contains(idType)) throw new IllegalArgumentException("Choose the type of ID document.");
        String idNumber = clean(r.idNumber()).toUpperCase(Locale.ROOT).replaceAll("[\\s-]", "");
        if (!idNumber.matches("^[A-Z0-9/]{4,30}$")) throw new IllegalArgumentException("Enter the ID number exactly as printed on the document.");
        byte[] front = decodeImage(r.idFront(), "ID card front");
        byte[] back = decodeImage(r.idBack(), "ID card back");
        byte[] selfie = decodeImage(r.selfie(), "selfie with the ID");

        User existing = users.findByEmailAndRole(email, "AGENT").orElse(null);
        if (existing != null) {
            if (existing.isEmailVerified()) throw new IllegalArgumentException("This email is already registered as an agent. Please sign in.");
            throw new IllegalArgumentException("This email is registered but not confirmed yet. Enter the confirmation code we emailed you, or request a new code.");
        }
        if (users.findByPhoneAndRole(phone, "AGENT").isPresent()) throw new IllegalArgumentException("This phone number is already registered as an agent.");
        String idHash = crypto.hash(idNumber);
        Number sameId = (Number) em.createNativeQuery("SELECT COUNT(*) FROM agent_profiles WHERE id_number_hash = :h AND status IN ('PENDING', 'APPROVED', 'SUSPENDED')")
                .setParameter("h", idHash).getSingleResult();
        if (sameId.longValue() > 0) throw new IllegalArgumentException("This ID document is already used by another agent account. Contact support if this is a mistake.");

        tx.executeWithoutResult(st -> {
            User u = User.builder()
                    .fullName(fullName)
                    .phone(phone)
                    .email(email)
                    .passwordHash(encoder.encode(password))
                    .pinHash("")
                    .accountNumber(accountNumbers.generate())
                    .role("AGENT")
                    .build();
            u = users.saveAndFlush(u);
            final UUID id = u.getId();
            em.createNativeQuery("INSERT INTO agent_profiles (user_id, status, shop_name, address, city, id_type, id_number_enc, id_number_hash, agent_code) "
                            + "VALUES (:u, 'PENDING', :shop, :addr, :city, :t, :enc, :h, :code)")
                    .setParameter("u", id).setParameter("shop", shop).setParameter("addr", address).setParameter("city", city)
                    .setParameter("t", idType).setParameter("enc", crypto.encryptText(idNumber, "agent-id:" + id)).setParameter("h", idHash)
                    .setParameter("code", AgentCodes.next(em))
                    .executeUpdate();
            storeDoc(id, "FRONT", front);
            storeDoc(id, "BACK", back);
            storeDoc(id, "SELFIE", selfie);
        });
        log.info("Agent application received: {}", email);
        adminAlerts.notifyAdmins(null, "agents", "AGENT_APPLICATION", "New agent application",
                fullName + " (" + shop + ", " + city + ") sent their details to become an agent. Open Agents to review.");
        otp.generateAndSend(email);
    }

    private void storeDoc(UUID userId, String kind, byte[] plain) {
        String type = contentTypeOf(plain);
        byte[] sealed = crypto.encrypt(plain, "agent-doc:" + userId + ":" + kind);
        em.createNativeQuery("INSERT INTO agent_documents (id, user_id, kind, content_type, size_bytes, data) VALUES (:id, :u, :k, :ct, :sz, :d)")
                .setParameter("id", UUID.randomUUID()).setParameter("u", userId).setParameter("k", kind)
                .setParameter("ct", type).setParameter("sz", plain.length).setParameter("d", sealed)
                .executeUpdate();
    }

    public void resendCode(String rawEmail) {
        String email = clean(rawEmail).toLowerCase(Locale.ROOT);
        User u = users.findByEmailAndRole(email, "AGENT").orElse(null);
        // The same answer whether or not the address is registered, so this cannot be used to find agents.
        if (u != null && !u.isEmailVerified()) otp.sendUnlessRecent(email);
    }

    public void confirmEmail(String rawEmail, String code) {
        String email = clean(rawEmail).toLowerCase(Locale.ROOT);
        User u = users.findByEmailAndRole(email, "AGENT").orElse(null);
        if (u == null || code == null || !code.trim().matches("\\d{4,10}") || !otp.verify(email, code.trim())) {
            throw new IllegalArgumentException("That code is not correct or has expired.");
        }
        if (!u.isEmailVerified()) {
            u.setEmailVerified(true);
            users.save(u);
        }
    }

    // ---------- sign in

    /** Sends a 6-digit sign-in code. Tells the person plainly when the email is not registered as an agent. */
    public void requestLoginCode(String rawEmail) {
        String email = clean(rawEmail).toLowerCase(Locale.ROOT);
        User u = users.findByEmailAndRole(email, "AGENT").orElse(null);
        if (u == null) throw new IllegalArgumentException("This email is not registered as an agent. Please sign up first.");
        if (!u.isActive() || u.isLocked()) throw new IllegalStateException("This agent account is not active. Please contact support.");
        if (u.getLoginLockedUntil() != null && u.getLoginLockedUntil().isAfter(Instant.now())) {
            throw new IllegalStateException("Too many wrong codes. Try again in a few minutes.");
        }
        try {
            otp.sendUnlessRecent(email);
        } catch (RuntimeException e) {
            log.warn("Agent sign-in code was not sent: {}", e.toString());
        }
    }

    public LoginOut login(String rawEmail, String code) {
        String email = clean(rawEmail).toLowerCase(Locale.ROOT);
        User u = users.findByEmailAndRole(email, "AGENT").orElse(null);
        if (u == null) throw new IllegalArgumentException("That code is not correct or has expired.");
        if (u.getLoginLockedUntil() != null && u.getLoginLockedUntil().isAfter(Instant.now())) {
            throw new IllegalStateException("Too many wrong codes. Try again in a few minutes.");
        }
        if (code == null || !code.trim().matches("\\d{4,10}") || !otp.verify(email, code.trim())) {
            int fails = u.getLoginFailedAttempts() + 1;
            u.setLoginFailedAttempts(fails >= MAX_FAILS ? 0 : fails);
            u.setLastLoginFailedAt(Instant.now());
            if (fails >= MAX_FAILS) u.setLoginLockedUntil(Instant.now().plusSeconds(LOCK_MINUTES * 60));
            users.save(u);
            throw new IllegalArgumentException("That code is not correct or has expired.");
        }
        if (!u.isActive() || u.isLocked()) throw new IllegalStateException("This agent account is not active. Please contact support.");
        // A correct code proves the agent owns this email address.
        if (!u.isEmailVerified()) u.setEmailVerified(true);
        u.setLoginFailedAttempts(0);
        u.setLoginLockedUntil(null);
        u.setPinAttempts(0);
        users.save(u);
        return issue(u);
    }

    public LoginOut refresh(String rawRefresh) {
        if (!jwt.isValid(rawRefresh) || !jwt.isRefreshToken(rawRefresh)) throw new IllegalArgumentException("Please sign in again.");
        RefreshToken stored = refreshTokens.findByJti(jwt.extractJti(rawRefresh)).orElseThrow(() -> new IllegalArgumentException("Please sign in again."));
        UUID userId = UUID.fromString(jwt.extractUserId(rawRefresh));
        if (stored.isRevoked() || stored.getExpiresAt().isBefore(Instant.now()) || !stored.getUserId().equals(userId)) {
            throw new IllegalArgumentException("Please sign in again.");
        }
        User u = users.findById(userId).orElseThrow(() -> new IllegalArgumentException("Please sign in again."));
        if (!"AGENT".equals(u.getRole()) || !u.isActive() || u.isLocked()) throw new IllegalArgumentException("Please sign in again.");
        stored.setRevoked(true);
        stored.setRevokedAt(Instant.now());
        refreshTokens.save(stored);
        return issue(u);
    }

    public void logout(String rawRefresh) {
        try {
            refreshTokens.findByJti(jwt.extractJti(rawRefresh)).ifPresent(t -> {
                t.setRevoked(true);
                refreshTokens.save(t);
            });
        } catch (RuntimeException ignored) {
            // A token that cannot be read is already useless.
        }
    }

    private LoginOut issue(User u) {
        String access = jwt.generateAccessToken(u.getId().toString(), "AGENT");
        String refresh = jwt.generateRefreshToken(u.getId().toString(), "AGENT");
        refreshTokens.save(RefreshToken.builder()
                .jti(jwt.extractJti(refresh))
                .userId(u.getId())
                .expiresAt(jwt.extractExpiration(refresh).toInstant())
                .revoked(false)
                .build());
        return new LoginOut(access, refresh, u.getFirstName(), "AGENT", statusOf(u.getId()));
    }

    // ---------- the agent's own record

    @SuppressWarnings("unchecked")
    public Map<String, Object> me(UUID userId) {
        List<Object[]> rows = em.createNativeQuery("SELECT p.status, p.shop_name, p.address, p.city, p.id_type, p.reject_reason, u.full_name, u.email, u.phone, u.account_number, p.agent_code "
                + "FROM agent_profiles p JOIN users u ON u.id = p.user_id WHERE p.user_id = :u").setParameter("u", userId).getResultList();
        if (rows.isEmpty()) throw new IllegalArgumentException("Agent account not found.");
        Object[] r = rows.get(0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", r[0]);
        m.put("shopName", r[1]);
        m.put("address", r[2]);
        m.put("city", r[3]);
        m.put("idType", r[4]);
        m.put("rejectReason", r[5]);
        m.put("fullName", r[6]);
        m.put("email", r[7]);
        m.put("phone", r[8]);
        m.put("accountNumber", r[9]);
        m.put("agentCode", r[10]);
        return m;
    }

    @SuppressWarnings("unchecked")
    private String statusOf(UUID userId) {
        List<Object> rows = em.createNativeQuery("SELECT status FROM agent_profiles WHERE user_id = :u").setParameter("u", userId).getResultList();
        return rows.isEmpty() ? "PENDING" : String.valueOf(rows.get(0));
    }

    // ---------- helpers

    private static String clean(String s) {
        return s == null ? "" : s.trim();
    }

    private static String text(String s, String what, int min, int max) {
        String t = clean(s).replaceAll("\\s+", " ");
        if (t.length() < min || t.length() > max || t.contains("<") || t.contains(">")) throw new IllegalArgumentException("Enter the " + what + ".");
        return t;
    }

    private static byte[] decodeImage(String data, String what) {
        if (data == null || data.isBlank()) throw new IllegalArgumentException("Please add the " + what + " photo.");
        String d = data.trim();
        int comma = d.indexOf(',');
        if (d.startsWith("data:") && comma > 0) d = d.substring(comma + 1);
        if (d.length() > MAX_IMAGE_BYTES * 4L / 3 + 16) throw new IllegalArgumentException("The " + what + " photo is too large. Please take it again.");
        byte[] bytes;
        try {
            bytes = Base64.getMimeDecoder().decode(d);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("The " + what + " photo could not be read. Please try again.");
        }
        if (bytes.length > MAX_IMAGE_BYTES) throw new IllegalArgumentException("The " + what + " photo is too large. Please take it again.");
        if (bytes.length < MIN_IMAGE_BYTES || contentTypeOf(bytes) == null) {
            throw new IllegalArgumentException("The " + what + " is not a usable photo. Please use a clear JPEG or PNG picture.");
        }
        return bytes;
    }

    /** From the first bytes, not from what the client claims. Null if it is not an accepted image. */
    static String contentTypeOf(byte[] b) {
        if (b == null || b.length < 12) return null;
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) return "image/jpeg";
        if ((b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return "image/png";
        if (b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F' && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return "image/webp";
        return null;
    }
}
