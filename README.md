# DeenWallet Transfer

DeenWallet Transfer is a digital wallet and money-transfer platform for Sierra Leone. Customers hold money in a wallet, move money between mobile-money services and banks, send money abroad, receive money from abroad, pay and get paid, buy WAEC result pins, and use cash services through approved agents.

This repository is the **server** (Spring Boot API) and the **web pages** it serves. The Android apps load those pages, so one change to a page updates the website and the apps together.

| Part | What it is | Address (production) |
|---|---|---|
| Customer app | `index.html` (Android app "DeenWallet Transfer") | `https://api.deenwallapp.com/index.html` |
| Admin app | `admin.html` (Android app "DeenWallet Admin") | `https://api.deenwallapp.com/admin.html` |
| Agents app | `agent.html` | `https://agents.deenwallapp.com` |
| Receive-from-abroad page | `abroad.html`, served at `/receive` | public |
| Payment page | `pay.html` (payment links) | public |
| API | Spring Boot, JSON over HTTPS | `https://api.deenwallapp.com` |

## What the platform does

**Customers (user app)**
- Wallet: balance, top-up, payouts, cash out and cash in, transaction history, notifications.
- Convert and send money between supported mobile-money services, and send to bank accounts.
- **Send abroad**: send from the wallet to mobile money in supported countries. Routes, rates and fees are set by admins; the app shows fee, rate and amount received before confirming. Failed transfers are refunded to the wallet.
- **Receive from abroad**: one permanent public Receive page (`/receive`). A sender enters the receiver's DeenWallet or registered mobile number, confirms the registered name and number, enters his or her own details (country, payment method, mobile-money number, full name, email, reason) and pays by mobile-money prompt. The receiver is credited and sees who paid and why in the notification, email and history; the sender gets a PDF receipt by email.
- Payment links and USSD pay links, saved recipients, WAEC result pins, optional card top-up/withdrawal and crypto services (switched on by flags).
- Identity verification (KYC) to raise daily limits, trusted devices, biometric login, delete account.
- **Support**: WhatsApp, email, and **Message Support** (create a ticket; tickets are listed as Open, Answered and Closed; a ticket support replied to carries a red 1 until opened).

**Agents (Agents app)**
- Own agent wallet and PIN. Cash in, cash out, transfers, WAEC pin sales (paid into the WAEC account), and **Send abroad for a customer**.
- Agents earn commissions; DeenWallet earns a fee on agent send-abroad. Fee and commission are set in Admin, Fees and limits, "Agents: send abroad".

**Admins (Admin app)** — the menu groups related sections into tabs:
- **Customers**: Users, KYC, Support lookup. **System**: Error logs, Server metrics. **Payments**: Payment links, Crypto orders, Failed payouts. **International Transfers**: Send abroad (routes, customer transfers, agent transfers) and Receive abroad (rates, money to move, payments). **Agents & Sales**: Agents, Cash out, WAEC pins. Plus Home, Wallet, Audit, Messaging (in-app notifications, email, support tickets), Fees and limits, Admin management, Profile and Security.
- Admins can be denied individual sections; super admins see everything.

## Technology

- Java 21, Spring Boot 4.1 (Spring MVC, Security, Data JPA, Validation, Mail), JWT (jjwt).
- PostgreSQL with Flyway migrations (`src/main/resources/db/migration`, currently V1 to V97).
- Firebase Admin (push notifications).
- Web pages: plain HTML/CSS/JavaScript in `src/main/resources/static`.
- Android apps: Capacitor shells that load the pages above (separate project).

## Payment and service providers

| Service | Provider | Notes |
|---|---|---|
| Mobile money, bank payouts, wallet accounts | Monime | Financial accounts: wallet (customers), MAIN, WAEC, agents |
| Money to and from abroad | pawaPay | Behind the `remit` provider interface for agent send-abroad; set `REMITTANCE_PROVIDER` (default `pawapay`) to switch |
| Card payments | LEOGC | Optional, `CARD_PAYMENTS_ENABLED` |
| Crypto | HoneyCoin | Optional, `CRYPTO_ENABLED` |
| Exchange rates | AllRatesToday | `ALLRATES_API_KEY` |
| Push, human check, protection | Firebase, Cloudflare Turnstile | |

To change the cross-border processor for agents: add one class implementing `remit.RemittanceProvider`, then set `REMITTANCE_PROVIDER`. Customer send-abroad still calls pawaPay directly.

## Money accounts and flows (important rules)

- Every customer payment that is WAEC goes into the **WAEC** Monime account; agent WAEC sales are swept from the agent account into WAEC.
- Agent send-abroad: the customer pays amount + DeenWallet fee + agent commission; the agent wallet is debited, and the commission is credited back. On completion send amount + fee is swept to MAIN; on failure the agent is refunded.
- A transfer that is paid in but cannot be paid out is held and then retried or refunded (see Failed or Delayed Transfers in the Terms).
- About 45 scheduled jobs (payout checks, wallet sweeps, expiries, send-abroad status checks every 30 s, retention) run on a pool of 6 threads.

## Running locally

Requirements: JDK 21, Maven, PostgreSQL.

```bash
# 1. create a database
createdb deenwallet_db

# 2. create a .env file in the project root (see Configuration), then
mvn spring-boot:run
```

Flyway creates and upgrades the schema on start (`ddl-auto: validate`). Server port: `SERVER_PORT`.

## Build and deploy

```bash
mvn clean package -DskipTests
```

Production runs on an Ubuntu VPS: the jar runs as the `deenwallet` systemd service, secrets are in `/var/www/deenwallet/deenwallet.env` (never committed), and the pages are served by the same jar. After changing Java code or adding a migration, rebuild and restart the service. A change to a page in `static/` needs no rebuild of the Android apps.

Changes are delivered as numbered PowerShell patch scripts (`pawapayNNN.ps1`) run from the project root in order; each is safe to run twice ("Already applied - nothing to do").

## Configuration

Settings come from environment variables or a `.env` file (real environment variables win). **Never commit secrets.** Groups:

| Group | Variables |
|---|---|
| Database | `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` |
| Security | `JWT_SECRET`, `KYC_ENCRYPTION_KEY`, `WAEC_PIN_ENCRYPTION_KEY`, `CORS_ALLOWED_ORIGINS`, `TURNSTILE_*`, `AUTOBAN_*`, `RATE_LIMIT_TRUST_FORWARDED_FOR` |
| First admin | `ADMIN_EMAIL`, `ADMIN_PHONE`, `ADMIN_PASSWORD`, `ADMIN_FORCE_RESET` |
| Monime | `MONIME_ACCESS_TOKEN`, `MONIME_SPACE_ID`, `MONIME_WEBHOOK_SECRET`, `MONIME_WALLET_FINANCIAL_ACCOUNT_ID`, `MONIME_DEFAULT_FINANCIAL_ACCOUNT_ID`, `MONIME_AGENT_FINANCIAL_ACCOUNT_ID`, `MONIME_WAEC_FINANCIAL_ACCOUNT_ID`, `MONIME_WAEC_ACCOUNT_SINCE` |
| pawaPay (abroad) | `PAWAPAY_ENABLED`, `PAWAPAY_BASE_URL`, `PAWAPAY_API_TOKEN`, `PAWAPAY_CALLBACK_SECRET`, `ABROAD_LINK_BASE_URL`, `ABROAD_RATE_URL`, `ALLRATES_API_KEY`, `REMITTANCE_PROVIDER` |
| Card (LEOGC) | `CARD_PAYMENTS_ENABLED`, `CARD_WITHDRAW_ENABLED`, `LEOGC_MERCHANT_KEY`, `LEOGC_PASSWORD`, `LEOGC_CHECKOUT_HOST` |
| Crypto (HoneyCoin) | `CRYPTO_ENABLED`, `HONEYCOIN_*`, `CRYPTO_*` |
| Wallet and cash | `WALLET_TOPUP_ENABLED`, `WALLET_TOPUP_MIN_SLE`, `BANK_WITHDRAW_ENABLED`, `USSD_*`, `PAY_LINK_BASE_URL` |
| KYC limits | `KYC_DAILY_LIMIT_*_MINOR`, `KYC_MAX_BALANCE_*_MINOR` |
| Email | `MAIL_*`, `QUEENSMTP_*`, `INBOX_IMAP_*`, `INBOX_SMTP_*` |
| Push | `FIREBASE_SERVICE_ACCOUNT_PATH`, `FIREBASE_WEB_CONFIG_PATH` |
| App updates | `APP_ANDROID_UPDATE_*`, `ADMIN_ANDROID_UPDATE_*` |
| Support | `SUPPORT_WHATSAPP` |
| Retention | `DATA_RETENTION_ENABLED`, `DATA_RETENTION_DAYS`, `TRANSACTION_ARCHIVE_*` |
| Other | `FRONTEND_BASE_URL`, `SERVER_PORT`, `APP_RELEASE_ID`, `MONITOR_AGENT_TOKEN` |

Fees, limits, rates and on/off switches that admins can change live (not in env) are in **Admin, Fees and limits** (money transfers, payment links, wallet payouts, WAEC, agents send abroad, crypto, card, cash out, cash in) and **Send Abroad** (routes and rates).

### Webhooks

Register these with the providers: Monime webhook (`WebhookController`), pawaPay callbacks `POST /api/v1/webhooks/pawapay/{secret}/{kind}` (deposits and remittances), HoneyCoin and LEOGC callbacks.

## Project layout

```
src/main/java/com/glr/deenwallet/
  auth, user, otp, kyc, account      sign-in, profiles, identity verification
  transaction, monime, wallet,       money movement, payouts, wallet, cash out/in
  userwallet, paylink, recipient
  pawapay, remit                     send/receive abroad, provider interface
  agent                              agents, agent wallet, WAEC sales, agent send-abroad
  waec                               WAEC result pins
  card, crypto                       optional card and crypto services
  support, mailbox, notification     tickets, email inbox, notifications and push
  admin, audit, monitoring,          admin API, audit log, error logs and metrics
  settings, maintenance, safety      platform settings, retention jobs
src/main/resources/
  db/migration                       Flyway migrations V1..V97
  static                             index.html, admin.html, agent.html, abroad.html, pay.html, terms.html, privacy.html ...
```

## Security notes

- Passwords and PINs are hashed; identity documents and agent-entered customer details are stored encrypted; document access is audit-logged.
- Rate limiting and automatic blocking protect sign-in and public endpoints (including the Receive-page look-up, 20 per 10 minutes per address).
- Admin sections can be restricted per admin; admins use password plus passcode/passkey options.
- Secrets live only in the environment file on the server.

## Legal pages

`terms.html` (Terms and Conditions) and `privacy.html` (Privacy Policy) are served from `static/`. Update the effective date when the text changes.

## Support

support@deenwallapp.com, WhatsApp support from the Support page of the app.
