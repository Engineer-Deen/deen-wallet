package com.glr.deenwallet.settings;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The fees and limits a super admin can change in the Admin app (menu: Fees &amp; Limits).
 * Every value has a default equal to what the platform used before this menu existed, so nothing changes until a super admin saves.
 * Values are kept in app_settings (keys start with "cfg.") and read from a copy in memory that is refreshed after every save
 * and once a minute; if the database cannot be read, the last good values (or the defaults) stay in use.
 */
@Service
public class PlatformSettings {

    private static final Logger log = LoggerFactory.getLogger(PlatformSettings.class);

    // Money transfers: the three parts of the transfer fee, in percent of the amount.
    public static final String TRANSFER_COLLECT = "cfg.transfer.collect_pct";
    public static final String TRANSFER_OWN = "cfg.transfer.own_pct";
    public static final String TRANSFER_PAYOUT = "cfg.transfer.payout_pct";
    // Payment links: one part, charged twice on USSD / mobile money (card uses the transfer parts).
    public static final String LINK_PART = "cfg.link.part_pct";
    // Wallet: the fee the payout provider takes when an admin pays out from the wallet.
    public static final String WALLET_PAYOUT = "cfg.wallet.payout_pct";
    // WAEC pins: service charge on the pin total.
    public static final String WAEC_FEE = "cfg.waec.fee_pct";
    public static final String WAEC_PRICE = "cfg.waec.price_sle";
    public static final String WAEC_MAX_PINS = "cfg.waec.max_pins";
    public static final String WAEC_AGENT_PRICE = "cfg.waec.agent_price_sle";
    public static final String WAEC_AGENT_MAX = "cfg.waec.agent_max_pins";
    public static final String AXB_FEE_PCT = "cfg.agent_abroad.fee_pct";
    public static final String AXB_FEE_FLAT = "cfg.agent_abroad.fee_flat_sle";
    public static final String AXB_COMM_PCT = "cfg.agent_abroad.commission_pct";
    public static final String AXB_COMM_FLAT = "cfg.agent_abroad.commission_flat_sle";
    public static final String AXB_MAX = "cfg.agent_abroad.max_sle";
    // Crypto send (account to account, in US dollars).
    public static final String SEND_MIN = "cfg.cryptosend.min_usd";
    public static final String SEND_MAX = "cfg.cryptosend.max_usd";
    public static final String SEND_DAY = "cfg.cryptosend.day_usd";
    // Crypto buy (paid in leones).
    public static final String BUY_MIN = "cfg.cryptobuy.min_sle";
    public static final String BUY_MAX = "cfg.cryptobuy.max_sle";
    public static final String BUY_DAY = "cfg.cryptobuy.day_sle";
    // Crypto withdraw (coin amounts, and the leone worth of one payout).
    public static final String WD_MIN = "cfg.cryptowd.min_coin";
    public static final String WD_MAX = "cfg.cryptowd.max_coin";
    public static final String WD_MIN_SLE = "cfg.cryptowd.min_sle";
    public static final String WD_MAX_SLE = "cfg.cryptowd.max_sle";
    // Crypto account fees: DeenWallet's own fee in percent of the coin amount (usual value 0 = no fee).
    public static final String CFEE_SEND = "cfg.cryptofee.send_pct";
    public static final String CFEE_WITHDRAW = "cfg.cryptofee.withdraw_pct";
    public static final String CFEE_DEPOSIT = "cfg.cryptofee.deposit_pct";
    // DeenWallet Cash Out (cash paid by an agent): fee in percent, and the smallest / largest one request in leones.
    public static final String CASHOUT_FEE = "cfg.cashout.fee_pct";
    // Crypto cash out: leones paid for one US dollar of USDT/USDC (0 = switched off), DeenWallet's conversion fee, and the coin limits.
    public static final String CCO_RATE = "cfg.cryptocashout.rate_sle";
    public static final String CCO_FEE = "cfg.cryptocashout.fee_pct";
    public static final String CCO_MIN = "cfg.cryptocashout.min_usd";
    public static final String CCO_MAX = "cfg.cryptocashout.max_usd";
    // Card payments (LEOGC): leones for one US dollar (0 = switched off), the small charge that links a card, smallest and largest card payment in dollars.
    public static final String CARD_RATE = "cfg.card.rate_sle";
    public static final String CARD_LINK_USD = "cfg.card.link_usd";
    public static final String CARD_MIN_USD = "cfg.card.min_usd";
    public static final String CARD_MAX_USD = "cfg.card.max_usd";
    public static final String CASHOUT_MIN = "cfg.cashout.min_sle";
    public static final String CASHOUT_MAX = "cfg.cashout.max_sle";
    // Cash out: from this cash amount DeenWallet takes a share (percent of the cash amount) out of the agent's fee. Below it the agent keeps all of the fee.
    public static final String CASHOUT_DW_FROM = "cfg.cashout.dw_from_sle";
    public static final String CASHOUT_DW_PCT = "cfg.cashout.dw_pct";
    // DeenWallet Cash In (an agent takes cash and adds it to a customer's balance): fee in percent, smallest / largest one cash in, agent commission.
    public static final String CASHIN_FEE = "cfg.cashin.fee_pct";
    public static final String CASHIN_MIN = "cfg.cashin.min_sle";
    public static final String CASHIN_MAX = "cfg.cashin.max_sle";
    public static final String CASHIN_AGENT = "cfg.cashin.agent_pct";

    /** One setting: its section, how it is shown, its default and the range it may be saved in. */
    public record Def(String key, String section, String label, String help, String unit, BigDecimal def, BigDecimal min, BigDecimal max, int scale) { }

    /** One section of the menu. */
    public record Section(String id, String title, String about, List<Def> items) { }

    private static BigDecimal d(String v) { return new BigDecimal(v); }

    private static final List<Section> SECTIONS = List.of(
            new Section("transfers", "Money transfers",
                    "The fee on a transfer between mobile money wallets and on bank or card withdrawals. It has three parts. The customer sees one total. "
                            + "The 'collection' part is also the fee when a customer adds money to the DeenWallet balance. Paying from the balance skips the collection part.",
                    List.of(
                            new Def(TRANSFER_COLLECT, "transfers", "Collection part", "Taken when the money is collected from the customer.", "%", d("1"), d("0"), d("10"), 2),
                            new Def(TRANSFER_OWN, "transfers", "DeenWallet part", "DeenWallet's own revenue.", "%", d("1"), d("0"), d("10"), 2),
                            new Def(TRANSFER_PAYOUT, "transfers", "Payout part", "Taken when the money is paid out.", "%", d("1"), d("0"), d("10"), 2))),
            new Section("links", "Payment links",
                    "A payment link paid with USSD or mobile money pays two parts of this size. A card payment on a link pays the three transfer parts above.",
                    List.of(new Def(LINK_PART, "links", "Each part (paid twice)", "For example 1 means a 2% fee on USSD or mobile money.", "%", d("1"), d("0"), d("10"), 2))),
            new Section("wallet", "Wallet payouts",
                    "The fee the payout provider takes when an admin pays out from the admin wallet or the wallet USSD menu. "
                            + "The customer top-up fee is the 'collection part' in Money transfers.",
                    List.of(new Def(WALLET_PAYOUT, "wallet", "Payout fee", "Taken on every admin wallet payout.", "%", d("1"), d("0"), d("10"), 2))),
            new Section("waec", "WAEC pins",
                    "The price of one pin, how many pins a customer can buy at once, and the service charge added when a customer pays by card or mobile money. "
                            + "A pin bought from the DeenWallet balance has no service charge. A new price applies to purchases made after you save. Approved WAEC agents sell at the agent price and keep the difference as commission.",
                    List.of(
                            new Def(WAEC_PRICE, "waec", "Price of one pin", "What one WAEC Result Pin costs the customer.", "SLE", d("35"), d("1"), d("100000"), 2),
                            new Def(WAEC_MAX_PINS, "waec", "Most pins in one purchase", "A customer cannot buy more than this at once.", "pins", d("5"), d("1"), d("20"), 0),
                            new Def(WAEC_FEE, "waec", "Service charge", "On the total price of the pins.", "%", d("2"), d("0"), d("20"), 2),
                            new Def(WAEC_AGENT_PRICE, "waec", "Agent selling price of one pin", "What an agent sells one pin for. The price of one pin above goes to DeenWallet and the rest is the agent's commission (for example 40 here and 35 above leaves 5 for the agent).", "SLE", d("40"), d("1"), d("100000"), 2),
                            new Def(WAEC_AGENT_MAX, "waec", "Most pins an agent sells at once", "One sale by an approved WAEC agent.", "pins", d("20"), d("1"), d("100"), 0))),
            new Section("agent-abroad", "Agents: send abroad",
                    "What an agent's customer pays on top of the amount sent when an agent sends money abroad: DeenWallet's own fee and the agent's commission. "
                            + "Both are added to the amount, so the customer pays the amount + both. DeenWallet keeps its fee; the commission goes to the agent's wallet. "
                            + "The exchange rate and the countries are set in Send abroad. New prices apply to transfers started after you save.",
                    List.of(
                            new Def(AXB_FEE_PCT, "agent-abroad", "DeenWallet fee", "DeenWallet's share, on the amount sent.", "%", d("2"), d("0"), d("30"), 2),
                            new Def(AXB_FEE_FLAT, "agent-abroad", "DeenWallet fee: fixed part", "Added to the DeenWallet fee on every transfer (0 for none).", "SLE", d("0"), d("0"), d("1000"), 2),
                            new Def(AXB_COMM_PCT, "agent-abroad", "Agent commission", "The agent's share, on the amount sent.", "%", d("1"), d("0"), d("20"), 2),
                            new Def(AXB_COMM_FLAT, "agent-abroad", "Agent commission: fixed part", "Added to the agent's commission on every transfer (0 for none).", "SLE", d("0"), d("0"), d("1000"), 2),
                            new Def(AXB_MAX, "agent-abroad", "Largest transfer", "The most an agent can send abroad in one transfer.", "SLE", d("50000"), d("1"), d("10000000"), 2))),
            new Section("crypto-send", "Crypto: send",
                    "Limits for sending USDT or USDC from one DeenWallet crypto account to another address. These limits are separate from the KYC limit.",
                    List.of(
                            new Def(SEND_MIN, "crypto-send", "Smallest send", "One transfer.", "USD", d("1"), d("0.01"), d("1000000"), 2),
                            new Def(SEND_MAX, "crypto-send", "Largest send", "One transfer.", "USD", d("1000"), d("0.01"), d("1000000"), 2),
                            new Def(SEND_DAY, "crypto-send", "Most per customer in 24 hours", "All sends and withdrawals together.", "USD", d("3000"), d("0.01"), d("10000000"), 2))),
            new Section("crypto-buy", "Crypto: buy",
                    "Limits for a customer paying leones to receive crypto. These limits are separate from the KYC limit.",
                    List.of(
                            new Def(BUY_MIN, "crypto-buy", "Smallest payment", "One payment.", "SLE", d("5"), d("1"), d("100000000"), 2),
                            new Def(BUY_MAX, "crypto-buy", "Largest payment", "One payment.", "SLE", d("2000"), d("1"), d("100000000"), 2),
                            new Def(BUY_DAY, "crypto-buy", "Most per customer in 24 hours", "All crypto payments together.", "SLE", d("5000"), d("1"), d("1000000000"), 2))),
            new Section("crypto-withdraw", "Crypto: withdraw",
                    "Limits for a customer turning crypto into leones. The payout provider has its own limits for the leone worth of one payout; keep these inside them.",
                    List.of(
                            new Def(WD_MIN, "crypto-withdraw", "Smallest withdrawal", "In coins (USDT or USDC).", "coins", d("2"), d("0.01"), d("1000000"), 2),
                            new Def(WD_MAX, "crypto-withdraw", "Largest withdrawal", "In coins (USDT or USDC).", "coins", d("1000"), d("0.01"), d("1000000"), 2),
                            new Def(WD_MIN_SLE, "crypto-withdraw", "Smallest payout worth", "The leone value of one payout.", "SLE", d("5"), d("1"), d("100000000"), 0),
                            new Def(WD_MAX_SLE, "crypto-withdraw", "Largest payout worth", "The leone value of one payout.", "SLE", d("15000"), d("1"), d("100000000"), 0))),
            new Section("crypto-fees", "Crypto: fees",
                    "DeenWallet's own fee on the crypto account, in coins. Send and Withdraw: the fee is taken from the balance on top of the amount, and given back if the transfer fails. "
                            + "Deposit: the fee is taken from each deposit that arrives (not from a coin returned after a failed withdrawal). The usual value is 0, which means no fee. "
                            + "Buying crypto with mobile money has no DeenWallet fee here, because HoneyCoin charges the customer's phone directly, so HoneyCoin's own rate and fee apply there.",
                    List.of(
                            new Def(CFEE_SEND, "crypto-fees", "Send fee", "Of the coin amount sent from the crypto account.", "%", d("0"), d("0"), d("10"), 2),
                            new Def(CFEE_WITHDRAW, "crypto-fees", "Withdraw fee", "Of the coin amount withdrawn to mobile money.", "%", d("0"), d("0"), d("10"), 2),
                            new Def(CFEE_DEPOSIT, "crypto-fees", "Deposit fee", "Of the coin amount deposited into the crypto account.", "%", d("0"), d("0"), d("10"), 2))),
            new Section("crypto-cashout", "Crypto: cash out",
                    "A customer turns USDT or USDC from their crypto account into cash paid by a DeenWallet agent. The coin goes to DeenWallet's own treasury wallet and the leones come from FREE money in the main account, "
                            + "so keep money in Main. You set the rate yourself: USDT and USDC are worth about 1 US dollar. The leones the customer gets are the coin amount times the rate, minus the conversion fee; "
                            + "the agent's Cash Out fee (see DeenWallet Cash Out) is taken from that. Leave the rate at 0 to switch crypto cash out off, and change it whenever the market moves.",
                    List.of(
                            new Def(CCO_RATE, "crypto-cashout", "Leones for 1 US dollar", "0 means crypto cash out is off. Update it when the dollar rate changes.", "SLE", d("0"), d("0"), d("1000"), 4),
                            new Def(CCO_FEE, "crypto-cashout", "Conversion fee", "Your margin, taken from the leones the coin is worth.", "%", d("2"), d("0"), d("20"), 2),
                            new Def(CCO_MIN, "crypto-cashout", "Smallest cash out", "In coins (USDT or USDC), one request.", "coins", d("5"), d("0.01"), d("1000000"), 2),
                            new Def(CCO_MAX, "crypto-cashout", "Largest cash out", "In coins (USDT or USDC), one request.", "coins", d("500"), d("0.01"), d("1000000"), 2))),
            new Section("card", "Card payments",
                    "A customer links a card (Visa or Mastercard) and adds money to the DeenWallet balance from it. The card is charged in US dollars on the payment provider's own page "
                            + "and the leones are added at the rate below. Linking a card is a small dollar charge that also goes into the balance. Leave the rate at 0 to switch card payments off. "
                            + "The provider keys must also be set on the server.",
                    List.of(
                            new Def(CARD_RATE, "card", "Leones for 1 US dollar", "0 means card payments are off. This is the rate customers get; update it when the dollar rate changes.", "SLE", d("0"), d("0"), d("1000"), 4),
                            new Def(CARD_LINK_USD, "card", "Charge to link a card", "Charged once when a customer links a card, and added to their balance.", "USD", d("1"), d("0.5"), d("50"), 2),
                            new Def(CARD_MIN_USD, "card", "Smallest card payment", "One payment.", "USD", d("1"), d("0.5"), d("100000"), 2),
                            new Def(CARD_MAX_USD, "card", "Largest card payment", "One payment.", "USD", d("500"), d("1"), d("100000"), 2))),
            new Section("cashout", "DeenWallet Cash Out",
                    "A customer asks for cash from the balance and a DeenWallet agent pays it in person. The fee is taken from the balance on top of the amount; "
                            + "the agent who pays the cash is credited the amount and keeps the fee. From the amount set in 'DeenWallet takes from', DeenWallet takes its share out of that fee. The usual fee is 0, which means no fee. A request that is not collected within 24 hours is cancelled and the money returned.",
                    List.of(
                            new Def(CASHOUT_FEE, "cashout", "Fee", "Of the cash amount, charged on top. The agent keeps it, minus DeenWallet's share on larger cash outs (below).", "%", d("0"), d("0"), d("2"), 2),
                            new Def(CASHOUT_MIN, "cashout", "Smallest cash out", "One request.", "SLE", d("5"), d("1"), d("100000000"), 2),
                            new Def(CASHOUT_MAX, "cashout", "Largest cash out", "One request.", "SLE", d("2000"), d("1"), d("100000000"), 2),
                            new Def(CASHOUT_DW_FROM, "cashout", "DeenWallet takes from", "A cash out of this amount or more gives DeenWallet a share of the agent's fee. Below it the agent keeps all of the fee.", "SLE", d("1000"), d("1"), d("100000000"), 2),
                            new Def(CASHOUT_DW_PCT, "cashout", "DeenWallet share", "Of the cash amount, taken out of the agent's fee on those larger cash outs (never more than the fee). 0 means DeenWallet takes nothing.", "%", d("0.5"), d("0"), d("2"), 2))),
            new Section("cashin", "DeenWallet Cash In",
                    "Agents add cash to a customer's DeenWallet balance. The fee is taken from the amount. 0 means no fee.",
                    List.of(
                            new Def(CASHIN_FEE, "cashin", "Fee", "Of the cash amount, taken from what the customer receives.", "%", d("0"), d("0"), d("10"), 2),
                            new Def(CASHIN_MIN, "cashin", "Smallest cash in", "One cash in.", "SLE", d("5"), d("1"), d("100000000"), 2),
                            new Def(CASHIN_MAX, "cashin", "Largest cash in", "One cash in.", "SLE", d("5000"), d("1"), d("100000000"), 2),
                            new Def(CASHIN_AGENT, "cashin", "Agent commission", "Of the cash amount, paid to an agent for each cash in. It comes out of the fee above and is never more than the fee.", "%", d("0.5"), d("0"), d("10"), 2))));

    private static final Map<String, Def> BY_KEY = new LinkedHashMap<>();
    static {
        for (Section s : SECTIONS) for (Def x : s.items()) BY_KEY.put(x.key(), x);
    }

    /** The values in use. Replaced as a whole, never edited, so readers always see a complete set. */
    private static volatile Map<String, BigDecimal> values = defaults();

    private final AppSettingRepository repo;

    public PlatformSettings(AppSettingRepository repo) {
        this.repo = repo;
    }

    private static Map<String, BigDecimal> defaults() {
        Map<String, BigDecimal> m = new HashMap<>();
        for (Def x : BY_KEY.values()) m.put(x.key(), x.def());
        return m;
    }

    /** The value in use for a key (the default when nothing was saved). */
    public static BigDecimal get(String key) {
        BigDecimal v = values.get(key);
        if (v != null) return v;
        Def x = BY_KEY.get(key);
        if (x == null) throw new IllegalArgumentException("Unknown setting " + key);
        return x.def();
    }

    /** A percentage setting as a fraction: 1 becomes 0.01. */
    public static BigDecimal fraction(String key) {
        return get(key).movePointLeft(2);
    }

    /** A setting in whole minor units (SLE 5 becomes 500). */
    public static long minor(String key) {
        return get(key).movePointRight(2).setScale(0, RoundingMode.HALF_UP).longValueExact();
    }

    public static List<Section> sections() {
        return SECTIONS;
    }

    public static Def def(String key) {
        return BY_KEY.get(key);
    }

    /** Reads the saved values. Anything missing, unreadable or outside its allowed range keeps its default. */
    @PostConstruct
    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    @Transactional(readOnly = true)
    public void refresh() {
        try {
            Map<String, BigDecimal> next = defaults();
            for (AppSetting s : repo.findAllById(BY_KEY.keySet())) {
                try {
                    BigDecimal v = new BigDecimal(s.getValue().trim());
                    Def x = BY_KEY.get(s.getKey());
                    if (v.compareTo(x.min()) >= 0 && v.compareTo(x.max()) <= 0) next.put(s.getKey(), v);
                    else log.warn("Setting {} is outside its range and is ignored", s.getKey());
                } catch (NumberFormatException e) {
                    log.warn("Setting {} is not a number and is ignored", s.getKey());
                }
            }
            values = next;
        } catch (RuntimeException e) {
            log.warn("Could not read the fees and limits; the last values stay in use: {}", e.getMessage());
        }
    }

    /**
     * Checks and saves changes for ONE section. Returns a line per changed value ("Label: old to new"), empty when nothing changed.
     * Nothing is saved unless every value is valid.
     */
    @Transactional
    public List<String> save(String sectionId, Map<String, String> input) {
        Section section = SECTIONS.stream().filter(s -> s.id().equals(sectionId)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Choose a section."));
        Map<String, BigDecimal> next = new LinkedHashMap<>();
        for (Def x : section.items()) {
            String raw = input == null ? null : input.get(x.key());
            if (raw == null || raw.isBlank()) { next.put(x.key(), get(x.key())); continue; }
            BigDecimal v;
            try { v = new BigDecimal(raw.trim()); } catch (NumberFormatException e) {
                throw new IllegalArgumentException(x.label() + ": enter a number.");
            }
            if (v.stripTrailingZeros().scale() > x.scale()) {
                throw new IllegalArgumentException(x.label() + ": use at most " + x.scale() + " decimal place" + (x.scale() == 1 ? "" : "s") + ".");
            }
            if (v.compareTo(x.min()) < 0 || v.compareTo(x.max()) > 0) {
                throw new IllegalArgumentException(x.label() + ": enter a value from " + x.min().toPlainString() + " to " + x.max().toPlainString() + ".");
            }
            next.put(x.key(), v);
        }
        check(sectionId, next);
        List<String> changes = new ArrayList<>();
        Instant now = Instant.now();
        for (Def x : section.items()) {
            BigDecimal old = get(x.key());
            BigDecimal v = next.get(x.key());
            if (old.compareTo(v) == 0) continue;
            repo.save(AppSetting.builder().key(x.key()).value(v.stripTrailingZeros().toPlainString()).updatedAt(now).build());
            changes.add(x.label() + ": " + old.stripTrailingZeros().toPlainString() + " to " + v.stripTrailingZeros().toPlainString() + " " + x.unit());
        }
        if (!changes.isEmpty()) {
            Map<String, BigDecimal> merged = new HashMap<>(values);
            merged.putAll(next);
            values = merged;
        }
        return changes;
    }

    /** Rules that tie the values of one section together. */
    private static void check(String sectionId, Map<String, BigDecimal> v) {
        switch (sectionId) {
            case "transfers" -> {
                if (v.get(TRANSFER_COLLECT).add(v.get(TRANSFER_OWN)).add(v.get(TRANSFER_PAYOUT)).compareTo(new BigDecimal("15")) > 0) {
                    throw new IllegalArgumentException("The three parts together cannot be more than 15%.");
                }
            }
            case "crypto-send" -> {
                if (v.get(SEND_MIN).compareTo(v.get(SEND_MAX)) > 0) throw new IllegalArgumentException("The smallest send cannot be more than the largest send.");
                if (v.get(SEND_MAX).compareTo(v.get(SEND_DAY)) > 0) throw new IllegalArgumentException("The 24-hour limit cannot be less than the largest send.");
            }
            case "crypto-buy" -> {
                if (v.get(BUY_MIN).compareTo(v.get(BUY_MAX)) > 0) throw new IllegalArgumentException("The smallest payment cannot be more than the largest payment.");
                if (v.get(BUY_MAX).compareTo(v.get(BUY_DAY)) > 0) throw new IllegalArgumentException("The 24-hour limit cannot be less than the largest payment.");
            }
            case "crypto-cashout" -> {
                if (v.get(CCO_MIN).compareTo(v.get(CCO_MAX)) > 0) throw new IllegalArgumentException("The smallest cash out cannot be more than the largest cash out.");
            }
            case "waec" -> {
                if (v.get(WAEC_AGENT_PRICE).compareTo(v.get(WAEC_PRICE)) < 0) throw new IllegalArgumentException("The agent selling price cannot be less than the price of one pin, or agents would earn no commission.");
            }
            case "card" -> {
                if (v.get(CARD_MIN_USD).compareTo(v.get(CARD_MAX_USD)) > 0) throw new IllegalArgumentException("The smallest card payment cannot be more than the largest.");
                if (v.get(CARD_LINK_USD).compareTo(v.get(CARD_MAX_USD)) > 0) throw new IllegalArgumentException("The charge to link a card cannot be more than the largest card payment.");
            }
            case "crypto-withdraw" -> {
                if (v.get(WD_MIN).compareTo(v.get(WD_MAX)) > 0) throw new IllegalArgumentException("The smallest withdrawal cannot be more than the largest withdrawal.");
                if (v.get(WD_MIN_SLE).compareTo(v.get(WD_MAX_SLE)) > 0) throw new IllegalArgumentException("The smallest payout worth cannot be more than the largest.");
            }
            default -> { }
        }
    }
}
