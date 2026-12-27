package com.glr.deenwallet.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.glr.deenwallet.kyc.KycCrypto;
import com.glr.deenwallet.pawapay.CrossBorderController;
import com.glr.deenwallet.pawapay.CrossBorderCorridor;
import com.glr.deenwallet.pawapay.CrossBorderCorridorRepository;
import com.glr.deenwallet.pawapay.CrossBorderNumbers;
import com.glr.deenwallet.pawapay.CrossBorderPricing;
import com.glr.deenwallet.remit.RemittanceProvider;
import com.glr.deenwallet.remit.RemittanceProviders;
import com.glr.deenwallet.remit.RemittanceRequest;
import com.glr.deenwallet.settings.PlatformSettings;
import com.glr.deenwallet.user.User;
import com.glr.deenwallet.user.UserRepository;
import com.glr.deenwallet.userwallet.WalletSweepService;
import com.glr.deenwallet.wallet.WalletService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * An agent sends money abroad for a walk-in customer. The customer hands over cash; the agent pays from his wallet and the
 * money is delivered by the active remittance provider (see RemittanceProvider: pawaPay today, replaceable).
 *
 * Money rules (same as the rest of DeenWallet Transfer):
 *  - the wallet is debited and the transfer saved in ONE database transaction, so money is never taken without a transfer;
 *  - the provider reference is created and saved BEFORE any provider call, so every call can be repeated without paying twice;
 *  - an unknown answer is never treated as a failure; it is checked again (callbacks only nudge, a 30-second job checks too);
 *  - when the transfer definitely cannot be delivered, the agent is refunded in the same database transaction that marks it refunded;
 *  - when it is delivered, DeenWallet's part (amount + DeenWallet fee) moves from the agents account to the main account.
 */
@Service
public class AgentAbroadService {

    private static final Logger log = LoggerFactory.getLogger(AgentAbroadService.class);
    private static final int MAX_SEND_ATTEMPTS = 10;     // about 5 minutes of "not now" answers, then the agent is refunded
    private static final int MAX_OPEN_PER_AGENT = 5;
    private static final Pattern NAME = Pattern.compile("^[\\p{L} .'-]{1,64}$");
    private static final Pattern TEXT = Pattern.compile("^[\\p{L}0-9 .,'#/()-]{2,120}$");
    private static final Pattern ISO3 = Pattern.compile("^[A-Z]{3}$");
    private static final List<String> ID_TYPES = List.of("NATIONAL_ID", "PASSPORT", "DRIVING_LICENSE", "RESIDENCE_PERMIT");

    private static final String COLS = "id, agent_id, status, provider, provider_ref, provider_status, provider_txn_id, country, country_name, "
            + "dest_provider, dest_provider_name, recipient_phone, recipient_first, recipient_last, send_minor, dw_fee_minor, commission_minor, "
            + "total_minor, receive_amount, receive_currency, fx_rate, sender_name, sender_enc, attempts, failure_code, failure_message, "
            + "to_char(created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"'), to_char(completed_at AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"')";

    @PersistenceContext
    private EntityManager em;

    private final TransactionTemplate tx;
    private final UserRepository users;
    private final WalletService walletService;
    private final WalletSweepService sweeps;
    private final CrossBorderPricing pricing;
    private final CrossBorderCorridorRepository corridors;
    private final RemittanceProviders providers;
    private final KycCrypto crypto;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ConcurrentHashMap<UUID, Object> agentLocks = new ConcurrentHashMap<>();

    public AgentAbroadService(TransactionTemplate tx, UserRepository users, WalletService walletService, WalletSweepService sweeps,
                              CrossBorderPricing pricing, CrossBorderCorridorRepository corridors, RemittanceProviders providers, KycCrypto crypto) {
        this.tx = tx;
        this.users = users;
        this.walletService = walletService;
        this.sweeps = sweeps;
        this.pricing = pricing;
        this.corridors = corridors;
        this.providers = providers;
        this.crypto = crypto;
    }

    /** One transfer row as read from the database. */
    private record Row(UUID id, UUID agentId, String status, String provider, UUID providerRef, String providerStatus, String providerTxnId,
                       String country, String countryName, String destProvider, String destProviderName, String recipientPhone,
                       String recipientFirst, String recipientLast, long sendMinor, long dwFeeMinor, long commissionMinor, long totalMinor,
                       BigDecimal receiveAmount, String receiveCurrency, BigDecimal fxRate, String senderName, String senderEnc,
                       int attempts, String failureCode, String failureMessage, String createdAt, String completedAt) { }

    private record Price(long sendMinor, long dwFeeMinor, long commissionMinor, long totalMinor, BigDecimal receiveAmount, String receiveCurrency, BigDecimal rate) { }

    // ----- what the app shows
    public boolean serviceOn() {
        try {
            return providers.active().enabled() && pricing.switchOn();
        } catch (IllegalStateException e) {
            return false;
        }
    }

    public Map<String, Object> config(UUID agentId) {
        requireAgent(agentId);
        Map<String, Object> m = new LinkedHashMap<>();
        boolean on = serviceOn();
        m.put("enabled", on);
        if (!on) return m;
        RemittanceProvider p = providers.active();
        List<Map<String, Object>> list = new ArrayList<>();
        for (CrossBorderCorridor c : corridors.findByEnabledTrueOrderBySortOrderAscCountryNameAscProviderNameAsc()) {
            if (c.getRate().signum() <= 0 || !p.canPay(c.getCountry(), c.getProvider())) continue;
            int[] len = CrossBorderNumbers.length(c.getDialCode());
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("id", c.getId());
            o.put("country", c.getCountry());
            o.put("countryName", c.getCountryName());
            o.put("dialCode", c.getDialCode());
            o.put("provider", c.getProvider());
            o.put("providerName", c.getProviderName());
            o.put("currency", c.getCurrency());
            o.put("numberMin", len[0]);
            o.put("numberMax", len[1]);
            list.add(o);
        }
        m.put("corridors", list);
        m.put("purposes", CrossBorderController.PURPOSES);
        m.put("sources", CrossBorderController.SOURCES);
        m.put("idTypes", ID_TYPES);
        m.put("maxMinor", PlatformSettings.minor(PlatformSettings.AXB_MAX));
        return m;
    }

    public Map<String, Object> quote(UUID agentId, Long corridorId, BigDecimal amount) {
        requireAgent(agentId);
        if (!serviceOn()) throw new IllegalStateException("Sending money abroad is not available right now.");
        return priceView(price(corridor(corridorId), amount));
    }

    private Map<String, Object> priceView(Price p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sendMinor", p.sendMinor());
        m.put("feeMinor", p.dwFeeMinor() + p.commissionMinor());
        m.put("totalMinor", p.totalMinor());
        m.put("commissionMinor", p.commissionMinor());
        m.put("netMinor", p.totalMinor() - p.commissionMinor());
        m.put("receiveAmount", p.receiveAmount().toPlainString());
        m.put("receiveCurrency", p.receiveCurrency());
        m.put("rate", p.rate().toPlainString());
        return m;
    }

    private CrossBorderCorridor corridor(Long id) {
        return corridors.findById(id == null ? -1L : id).orElseThrow(() -> new IllegalArgumentException("Choose a country and a mobile money provider."));
    }

    /** The customer pays the amount plus DeenWallet's fee plus the agent's commission; the recipient gets the amount at the corridor rate. */
    private Price price(CrossBorderCorridor c, BigDecimal amount) {
        CrossBorderPricing.Quote q = pricing.quote(c, amount);   // checks the route and the amount, and works out what the recipient gets
        long send = amount.movePointRight(2).setScale(0, RoundingMode.UNNECESSARY).longValueExact();
        if (send > PlatformSettings.minor(PlatformSettings.AXB_MAX)) {
            throw new IllegalArgumentException("The most you can send in one transfer is " + money(PlatformSettings.minor(PlatformSettings.AXB_MAX)) + ".");
        }
        long dw = part(send, PlatformSettings.AXB_FEE_PCT, PlatformSettings.AXB_FEE_FLAT);
        long com = part(send, PlatformSettings.AXB_COMM_PCT, PlatformSettings.AXB_COMM_FLAT);
        return new Price(send, dw, com, send + dw + com, q.receiveAmount(), q.receiveCurrency(), q.rate());
    }

    private static long part(long sendMinor, String pctKey, String flatKey) {
        long pct = BigDecimal.valueOf(sendMinor).multiply(PlatformSettings.get(pctKey)).divide(BigDecimal.valueOf(100), 0, RoundingMode.HALF_UP).longValueExact();
        return pct + PlatformSettings.minor(flatKey);
    }

    private static String money(long minor) {
        return "SLE " + BigDecimal.valueOf(minor, 2).setScale(2, RoundingMode.UNNECESSARY).toPlainString();
    }

    private User requireAgent(UUID agentId) {
        User a = users.findById(agentId).orElseThrow(() -> new IllegalArgumentException("Agent account not found."));
        if (!"AGENT".equals(a.getRole()) || !a.isActive()) throw new IllegalStateException("Your agent account is not available.");
        return a;
    }

    // ----- starting a transfer
    public record SendIn(String requestId, Long corridorId, BigDecimal amount, BigDecimal expectedTotal,
                         String recipientPhone, String recipientFirstName, String recipientLastName,
                         String senderFirstName, String senderLastName, String senderPhone, String nationality,
                         String addressLine, String city, String postalCode, String idType, String idNumber,
                         String purposeOfFunds, String sourceOfFunds, String pin) { }

    public Map<String, Object> send(UUID agentId, SendIn in) {
        User agent = requireAgent(agentId);
        if (!serviceOn()) throw new IllegalStateException("Sending money abroad is not available right now.");
        if (agent.getPinHash() == null || agent.getPinHash().isEmpty()) throw new IllegalArgumentException("Create your PIN first.");
        walletService.verifyPin(agent, in.pin());
        final String rid = in.requestId() == null ? "" : in.requestId().trim();
        if (!rid.matches("[A-Za-z0-9-]{8,64}")) throw new IllegalArgumentException("Please close this window and try again.");

        synchronized (agentLocks.computeIfAbsent(agentId, k -> new Object())) {
            Row again = loadByRequest(agentId, rid);
            if (again != null) return view(again);   // the same tap sent twice: show the first transfer

            CrossBorderCorridor c = corridor(in.corridorId());
            RemittanceProvider provider = providers.active();
            Price p = price(c, in.amount());
            if (in.expectedTotal() != null && in.expectedTotal().movePointRight(2).compareTo(BigDecimal.valueOf(p.totalMinor())) != 0) {
                throw new IllegalArgumentException("The price changed. Go back and check the new amount.");
            }
            if (!provider.canPay(c.getCountry(), c.getProvider())) throw new IllegalArgumentException("Sending to this country is not available right now. Please try again later.");
            provider.ensureCapacity(c.getCountry(), c.getProvider(), c.getCurrency(), p.receiveAmount());
            Number open = (Number) em.createNativeQuery("SELECT COUNT(*) FROM agent_abroad_transfers WHERE agent_id = :a AND status = 'REMITTING'")
                    .setParameter("a", agentId).getSingleResult();
            if (open.longValue() >= MAX_OPEN_PER_AGENT) throw new IllegalArgumentException("You have transfers still in progress. Wait for them to finish.");

            String recipientPhone = CrossBorderNumbers.normalize(c.getDialCode(), in.recipientPhone());
            String rFirst = name(in.recipientFirstName(), "Enter the receiver's first name.");
            String rLast = name(in.recipientLastName(), "Enter the receiver's last name.");
            RemittanceRequest.Sender sender = sender(in);

            final UUID id = UUID.randomUUID();
            final UUID ref = UUID.randomUUID();
            final String senderName = sender.firstName() + " " + sender.lastName();
            final String enc;
            try {
                enc = crypto.encryptText(mapper.writeValueAsString(sender), "axb:" + id);
            } catch (Exception e) {
                throw new IllegalStateException("Sending money abroad is temporarily unavailable.");
            }
            final String note = "Send abroad to " + rFirst + " " + rLast + " (" + c.getCountryName() + ")";
            Boolean saved = tx.execute(st -> {
                int n = em.createNativeQuery("INSERT INTO agent_abroad_transfers (id, agent_id, request_id, status, provider, provider_ref, country, country_name, "
                                + "dest_provider, dest_provider_name, recipient_phone, recipient_first, recipient_last, send_minor, dw_fee_minor, commission_minor, "
                                + "total_minor, receive_amount, receive_currency, fx_rate, sender_name, sender_enc) "
                                + "VALUES (:id, :a, :r, 'REMITTING', :pv, :ref, :co, :cn, :dp, :dn, :rp, :rf, :rl, :s, :d, :c, :t, :ra, :rc, :fx, :sn, :se) "
                                + "ON CONFLICT (agent_id, request_id) DO NOTHING")
                        .setParameter("id", id).setParameter("a", agentId).setParameter("r", rid).setParameter("pv", provider.id()).setParameter("ref", ref)
                        .setParameter("co", c.getCountry()).setParameter("cn", c.getCountryName()).setParameter("dp", c.getProvider()).setParameter("dn", c.getProviderName())
                        .setParameter("rp", recipientPhone).setParameter("rf", rFirst).setParameter("rl", rLast)
                        .setParameter("s", p.sendMinor()).setParameter("d", p.dwFeeMinor()).setParameter("c", p.commissionMinor()).setParameter("t", p.totalMinor())
                        .setParameter("ra", p.receiveAmount()).setParameter("rc", p.receiveCurrency()).setParameter("fx", p.rate())
                        .setParameter("sn", senderName).setParameter("se", enc).executeUpdate();
                if (n == 0) return false;
                walletService.debitAgentForAbroad(agentId, p.totalMinor(), p.commissionMinor(), note);
                return true;
            });
            if (!Boolean.TRUE.equals(saved)) {
                Row same = loadByRequest(agentId, rid);
                if (same != null) return view(same);
                throw new IllegalStateException("Could not start the transfer. Please try again.");
            }
            walletService.notifyAgent(agentId, "Money sent abroad", "You started a transfer abroad for a customer.", new String[][] {
                    {"To", rFirst + " " + rLast}, {"Country", c.getCountryName()}, {"Collected from the customer", money(p.totalMinor())},
                    {"Your commission", money(p.commissionMinor())}, {"Reference", reference(id)}});
            advance(id);
        }
        // Row loaded after the lock so the answer reflects any step already done.
        UUID id2 = idByRequest(agentId, rid);
        return id2 == null ? Map.of() : view(load(id2));
    }

    private RemittanceRequest.Sender sender(SendIn in) {
        String first = name(in.senderFirstName(), "Enter the customer's first name.");
        String last = name(in.senderLastName(), "Enter the customer's last name.");
        String d = in.senderPhone() == null ? "" : in.senderPhone().replaceAll("[^0-9]", "");
        if (d.startsWith("232")) d = d.substring(3);
        if (d.startsWith("0")) d = d.substring(1);
        if (!d.matches("^[0-9]{8}$")) throw new IllegalArgumentException("Enter the customer's Sierra Leone phone number (8 digits).");
        String nat = in.nationality() == null ? "" : in.nationality().trim().toUpperCase();
        if (!ISO3.matcher(nat).matches()) throw new IllegalArgumentException("Choose the customer's nationality.");
        String line = text(in.addressLine(), "Enter the customer's home address.");
        String city = text(in.city(), "Enter the customer's city or town.");
        String postal = in.postalCode() == null ? "" : in.postalCode().trim();
        if (postal.isEmpty()) postal = "00000";   // Sierra Leone has no postal codes
        if (!Pattern.matches("^[A-Za-z0-9 -]{2,12}$", postal)) throw new IllegalArgumentException("The postal code is not valid.");
        String idType = in.idType() == null ? "" : in.idType().trim();
        if (!ID_TYPES.contains(idType)) throw new IllegalArgumentException("Choose the customer's ID type.");
        String idNo = in.idNumber() == null ? "" : in.idNumber().trim();
        if (!Pattern.matches("^[A-Za-z0-9 /-]{3,40}$", idNo)) throw new IllegalArgumentException("Enter the customer's ID number.");
        if (!CrossBorderController.PURPOSES.contains(in.purposeOfFunds())) throw new IllegalArgumentException("Choose the reason for the transfer.");
        if (!CrossBorderController.SOURCES.contains(in.sourceOfFunds())) throw new IllegalArgumentException("Choose where the customer's money comes from.");
        return new RemittanceRequest.Sender(first, last, nat, "232" + d, line, postal, city, "SLE", idType, idNo, in.purposeOfFunds(), in.sourceOfFunds());
    }

    private static String name(String raw, String message) {
        String n = raw == null ? "" : raw.trim().replaceAll("\\s+", " ");
        if (!NAME.matcher(n).matches()) throw new IllegalArgumentException(message);
        return n;
    }

    private static String text(String raw, String message) {
        String n = raw == null ? "" : raw.trim().replaceAll("\\s+", " ");
        if (!TEXT.matcher(n).matches()) throw new IllegalArgumentException(message);
        return n;
    }

    // ----- moving a transfer forward
    /** Moves one transfer as far as it can right now. Safe to call any number of times, from callbacks and from the job. */
    public void advance(UUID id) {
        for (int step = 0; step < 3; step++) {
            Row r = load(id);
            if (r == null || !"REMITTING".equals(r.status())) return;
            Progress before = new Progress(r.providerStatus(), r.attempts());
            RemittanceProvider p = providers.byId(r.provider()).orElse(null);
            if (p == null) {
                log.error("Agent transfer {} was started with the payment processor '{}' which is not installed", id, r.provider());
                return;
            }
            if (r.providerStatus() == null) doSend(r, p); else doCheck(r, p);
            Row after = load(id);
            if (after == null || !"REMITTING".equals(after.status())) return;
            if (before.equals(new Progress(after.providerStatus(), after.attempts()))) return;   // waiting for the processor
        }
    }

    private record Progress(String status, int attempts) { }

    private void doSend(Row r, RemittanceProvider p) {
        RemittanceRequest req = request(r);
        RemittanceProvider.Result res = p.send(req);
        switch (res.outcome()) {
            case ACCEPTED -> exec("UPDATE agent_abroad_transfers SET provider_status = 'ACCEPTED', attempts = 0, updated_at = now() WHERE id = :id AND status = 'REMITTING'", r.id());
            case RETRY_LATER -> {
                if (r.attempts() + 1 >= MAX_SEND_ATTEMPTS) refund(r.id(), res.failureCode(), res.failureMessage());
                else exec("UPDATE agent_abroad_transfers SET attempts = attempts + 1, updated_at = now() WHERE id = :id AND status = 'REMITTING'", r.id());
            }
            case FAILED -> refund(r.id(), res.failureCode(), res.failureMessage());
            default -> { }   // UNKNOWN: no answer, ask again later with the same reference
        }
    }

    private void doCheck(Row r, RemittanceProvider p) {
        RemittanceProvider.Result res = p.check(r.providerRef());
        switch (res.outcome()) {
            case COMPLETED -> complete(r.id(), res.providerTxnId());
            case FAILED -> refund(r.id(), res.failureCode(), res.failureMessage());
            case NOT_FOUND -> exec("UPDATE agent_abroad_transfers SET provider_status = NULL, updated_at = now() WHERE id = :id AND status = 'REMITTING'", r.id());   // never received: sending again with the same reference is safe
            default -> { }   // PENDING / UNKNOWN: wait
        }
    }

    private RemittanceRequest request(Row r) {
        try {
            RemittanceRequest.Sender s = mapper.readValue(crypto.decryptText(r.senderEnc(), "axb:" + r.id()), RemittanceRequest.Sender.class);
            return new RemittanceRequest(r.providerRef(), r.receiveAmount(), r.receiveCurrency(), r.country(), r.destProvider(), r.recipientPhone(),
                    r.recipientFirst(), r.recipientLast(), BigDecimal.valueOf(r.sendMinor(), 2), "SLE", r.fxRate(),
                    BigDecimal.valueOf(r.dwFeeMinor() + r.commissionMinor(), 2), s);
        } catch (Exception e) {
            throw new IllegalStateException("Could not read the customer details of transfer " + r.id(), e);
        }
    }

    private void complete(UUID id, String providerTxnId) {
        final Row[] done = new Row[1];
        tx.executeWithoutResult(st -> {
            Row r = lock(id);
            if (r == null || !"REMITTING".equals(r.status())) return;
            em.createNativeQuery("UPDATE agent_abroad_transfers SET status = 'COMPLETED', provider_txn_id = :t, completed_at = now(), updated_at = now() WHERE id = :id")
                    .setParameter("t", providerTxnId == null ? null : providerTxnId.length() > 80 ? providerTxnId.substring(0, 80) : providerTxnId).setParameter("id", id).executeUpdate();
            // Delivered: DeenWallet's part (the amount sent + its fee) leaves the agents account for the main account. The commission stays with the agent.
            sweeps.accrueFrom("axb-" + id, WalletSweepService.FROM_AGENT, WalletSweepService.MAIN, r.sendMinor() + r.dwFeeMinor(), "Agent transfer abroad " + reference(id));
            done[0] = r;
        });
        if (done[0] != null) {
            Row r = done[0];
            walletService.notifyAgent(r.agentId(), "Transfer abroad delivered", r.recipientFirst() + " " + r.recipientLast() + " has received the money.", new String[][] {
                    {"Country", r.countryName()}, {"Received", r.receiveAmount().stripTrailingZeros().toPlainString() + " " + r.receiveCurrency()},
                    {"Your commission", money(r.commissionMinor())}, {"Reference", reference(id)}});
        }
    }

    private void refund(UUID id, String code, String message) {
        final Row[] done = new Row[1];
        tx.executeWithoutResult(st -> {
            Row r = lock(id);
            if (r == null || !"REMITTING".equals(r.status())) return;
            walletService.refundAgentForAbroad(r.agentId(), r.totalMinor() - r.commissionMinor(),
                    "Refund: send abroad to " + r.recipientFirst() + " " + r.recipientLast());
            em.createNativeQuery("UPDATE agent_abroad_transfers SET status = 'REFUNDED', failure_code = :c, failure_message = :m, completed_at = now(), updated_at = now() WHERE id = :id")
                    .setParameter("c", cut(code == null || code.isBlank() ? "REMITTANCE_FAILED" : code, 64)).setParameter("m", cut(message, 500)).setParameter("id", id).executeUpdate();
            done[0] = r;
        });
        if (done[0] != null) {
            Row r = done[0];
            log.warn("Agent transfer {} was not delivered and was refunded: {} {}", id, code, message);
            walletService.notifyAgent(r.agentId(), "Transfer abroad not delivered", "The transfer to " + r.recipientFirst() + " " + r.recipientLast()
                    + " could not be delivered. What you paid has been returned to your wallet. Give the customer their money back.", new String[][] {
                    {"Country", r.countryName()}, {"Returned to your wallet", money(r.totalMinor() - r.commissionMinor())}, {"Reference", reference(id)}});
        }
    }

    /** A callback only says "look at this one": the real status is read from the processor by advance(). */
    public void onProviderEvent(UUID providerRef) {
        try {
            List<?> ids = em.createNativeQuery("SELECT id FROM agent_abroad_transfers WHERE provider_ref = :r").setParameter("r", providerRef).getResultList();
            for (Object o : ids) advance(UUID.fromString(String.valueOf(o)));
        } catch (RuntimeException e) {
            log.warn("Could not check the agent transfer for callback {}: {}", providerRef, e.toString());
        }
    }

    /** Safety net: callbacks can be late or lost, so every open transfer is checked again every 30 seconds. */
    @Scheduled(fixedDelay = 30_000, initialDelay = 75_000)
    public void checkOpenTransfers() {
        try {
            List<?> ids = em.createNativeQuery("SELECT id FROM agent_abroad_transfers WHERE status = 'REMITTING' AND created_at < now() - interval '15 seconds' ORDER BY created_at LIMIT 50").getResultList();
            for (Object o : ids) {
                try {
                    advance(UUID.fromString(String.valueOf(o)));
                } catch (Exception e) {
                    log.warn("Could not check agent transfer {}: {}", o, e.toString());
                }
            }
        } catch (RuntimeException e) {
            log.warn("Could not list open agent transfers: {}", e.toString());
        }
    }

    // ----- the agent's list
    public List<Map<String, Object>> recent(UUID agentId, int limit) {
        requireAgent(agentId);
        List<?> rows = em.createNativeQuery("SELECT " + COLS + " FROM agent_abroad_transfers WHERE agent_id = :a ORDER BY created_at DESC LIMIT :n")
                .setParameter("a", agentId).setParameter("n", Math.max(1, Math.min(limit, 50))).getResultList();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : rows) out.add(view(toRow((Object[]) o)));
        return out;
    }

    public Map<String, Object> get(UUID agentId, UUID id) {
        requireAgent(agentId);
        Row r = load(id);
        if (r == null || !r.agentId().equals(agentId)) throw new IllegalArgumentException("Transfer not found.");
        Map<String, Object> v = view(r);
        try {   // the sender's contact details for the receipt (the ID number is never sent to the app)
            RemittanceRequest.Sender s = mapper.readValue(crypto.decryptText(r.senderEnc(), "axb:" + r.id()), RemittanceRequest.Sender.class);
            v.put("senderPhone", "+" + s.phone());
            v.put("senderAddress", s.addressLine() + ", " + s.city());
        } catch (Exception e) {
            // the receipt then shows the sender's name only
        }
        return v;
    }

    // ----- the admin's list
    /** Newest transfers first; q matches the reference (AX-...), the id, the agent, the customer, the receiver or the status. */
    public List<Map<String, Object>> adminList(String q) {
        String needle = q == null ? "" : q.trim().toLowerCase(java.util.Locale.ROOT).replace(" ", "");
        List<?> rows = em.createNativeQuery("SELECT " + COLS + " FROM agent_abroad_transfers ORDER BY created_at DESC LIMIT 1000").getResultList();
        Map<UUID, String> agentNames = new java.util.HashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : rows) {
            Row r = toRow((Object[]) o);
            String agent = agentNames.computeIfAbsent(r.agentId(), this::agentLabel);
            if (!needle.isEmpty()) {
                String hay = (reference(r.id()) + " " + r.id() + " " + agent + " " + r.senderName() + " " + r.recipientFirst() + r.recipientLast()
                        + " " + r.recipientPhone() + " " + r.destProviderName() + " " + r.countryName() + " " + r.status() + " " + r.providerTxnId())
                        .toLowerCase(java.util.Locale.ROOT).replace(" ", "");
                if (!hay.contains(needle)) continue;
            }
            out.add(adminView(r, agent));
            if (out.size() >= 60) break;
        }
        return out;
    }

    /** Asks the payment processor again about one transfer and returns its new state. */
    public Map<String, Object> adminCheck(UUID id) {
        Row r = load(id);
        if (r == null) throw new IllegalArgumentException("Transfer not found.");
        advance(id);
        Row after = load(id);
        return adminView(after == null ? r : after, agentLabel(r.agentId()));
    }

    private String agentLabel(UUID agentId) {
        return users.findById(agentId).map(u -> {
            String n = u.getFullName() == null ? "" : u.getFullName().trim();
            return n.isEmpty() ? String.valueOf(u.getPhone()) : n + " (" + u.getPhone() + ")";
        }).orElse("Agent");
    }

    private Map<String, Object> adminView(Row r, String agent) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.id());
        m.put("reference", reference(r.id()));
        m.put("status", r.status());
        m.put("agent", agent);
        m.put("customer", r.senderName());
        m.put("recipientName", r.recipientFirst() + " " + r.recipientLast());
        m.put("recipientPhone", r.recipientPhone());
        m.put("country", r.countryName());
        m.put("destProvider", r.destProviderName());
        m.put("provider", r.provider());
        m.put("providerTxnId", r.providerTxnId());
        m.put("providerStatus", r.providerStatus());
        m.put("sendMinor", r.sendMinor());
        m.put("dwFeeMinor", r.dwFeeMinor());
        m.put("commissionMinor", r.commissionMinor());
        m.put("totalMinor", r.totalMinor());
        m.put("receiveAmount", r.receiveAmount().stripTrailingZeros().toPlainString());
        m.put("receiveCurrency", r.receiveCurrency());
        m.put("attempts", r.attempts());
        m.put("failureCode", r.failureCode());
        m.put("failureMessage", r.failureMessage());
        m.put("createdAt", r.createdAt());
        m.put("completedAt", r.completedAt());
        return m;
    }

    private Map<String, Object> view(Row r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.id());
        m.put("reference", reference(r.id()));
        m.put("status", r.status());
        m.put("to", r.recipientFirst() + " " + r.recipientLast());
        m.put("country", r.countryName());
        m.put("provider", r.destProviderName());
        m.put("sendMinor", r.sendMinor());
        m.put("totalMinor", r.totalMinor());
        m.put("commissionMinor", r.commissionMinor());
        m.put("receiveAmount", r.receiveAmount().stripTrailingZeros().toPlainString());
        m.put("receiveCurrency", r.receiveCurrency());
        m.put("customer", r.senderName());
        m.put("feeMinor", r.totalMinor() - r.sendMinor());
        m.put("receiverPhone", r.recipientPhone());
        m.put("failureMessage", "REFUNDED".equals(r.status()) ? "It could not be delivered. What you paid is back in your wallet." : null);
        m.put("createdAt", r.createdAt());
        m.put("completedAt", r.completedAt());
        return m;
    }

    static String reference(UUID id) {
        return "AX-" + id.toString().replace("-", "").substring(0, 8).toUpperCase();
    }

    // ----- database helpers
    private Row load(UUID id) {
        List<?> l = em.createNativeQuery("SELECT " + COLS + " FROM agent_abroad_transfers WHERE id = :id").setParameter("id", id).getResultList();
        return l.isEmpty() ? null : toRow((Object[]) l.get(0));
    }

    private Row lock(UUID id) {
        List<?> l = em.createNativeQuery("SELECT " + COLS + " FROM agent_abroad_transfers WHERE id = :id FOR UPDATE").setParameter("id", id).getResultList();
        return l.isEmpty() ? null : toRow((Object[]) l.get(0));
    }

    private Row loadByRequest(UUID agentId, String rid) {
        UUID id = idByRequest(agentId, rid);
        return id == null ? null : load(id);
    }

    private UUID idByRequest(UUID agentId, String rid) {
        List<?> l = em.createNativeQuery("SELECT id FROM agent_abroad_transfers WHERE agent_id = :a AND request_id = :r").setParameter("a", agentId).setParameter("r", rid).getResultList();
        return l.isEmpty() ? null : UUID.fromString(String.valueOf(l.get(0)));
    }

    private void exec(String sql, UUID id) {
        tx.executeWithoutResult(st -> em.createNativeQuery(sql).setParameter("id", id).executeUpdate());
    }

    private static Row toRow(Object[] o) {
        return new Row(uuid(o[0]), uuid(o[1]), (String) o[2], (String) o[3], uuid(o[4]), (String) o[5], (String) o[6], (String) o[7], (String) o[8],
                (String) o[9], (String) o[10], (String) o[11], (String) o[12], (String) o[13], ((Number) o[14]).longValue(), ((Number) o[15]).longValue(),
                ((Number) o[16]).longValue(), ((Number) o[17]).longValue(), (BigDecimal) o[18], (String) o[19], (BigDecimal) o[20], (String) o[21], (String) o[22],
                ((Number) o[23]).intValue(), (String) o[24], (String) o[25], (String) o[26], (String) o[27]);
    }

    private static UUID uuid(Object o) {
        return o instanceof UUID u ? u : UUID.fromString(String.valueOf(o));
    }

    private static String cut(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
