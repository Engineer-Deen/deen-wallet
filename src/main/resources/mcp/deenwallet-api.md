# DeenWallet Partner API

Collect payments from your customers with the DeenWallet API. Customers pay with Orange Money or Africell Money, and the money (minus your fee) is added to your business wallet.


## How it works

1. Your website or app asks DeenWallet for a payment: you send the amount and your own order number (the reference).

2. DeenWallet answers with a payUrl. This is a ready-made payment page with your business name on it.

3. You send your customer to that page. They choose Orange Money, Africell Money, a card, or their DeenWallet account, and pay. You do not build any payment screen.

4. The moment the payment is confirmed, DeenWallet adds the money to your business wallet and sends a message (a webhook) to your server.

5. Your server reads the message, finds the order by its reference, and marks it as paid. That is when you give your customer what they bought.

6. You withdraw from your business wallet to mobile money or a bank whenever you like (Wallet tab).

Never mark an order as paid just because the customer came back to your site. Only the webhook, or a check of the deposit with your key, proves the money arrived.


## Quick start

1. Open Developer and copy your Account ID (it starts with acct_).

2. Create a test key (dw_test_...) under Keys. Test keys use fake money, so you cannot lose anything while you learn.

3. Create a deposit with the call below. Open the payUrl it returns to see the page your customers will see.

4. In Developer, save your webhook address (a page on your server that can receive a POST). Copy the signing secret.

5. Finish the test deposit with POST /test/deposits/{reference}/complete. Your webhook receives deposit.completed, exactly as it will with real money.

6. When the whole flow works, create a live key (dw_live_...), put it on your server in place of the test key, and you are live.


## Base address

```
https://api.deenwallapp.com/v1
```


## Keys and test mode

Create keys under Developer. A live key (dw_live_...) moves real money. A test key (dw_test_...) works the same way but uses fake money: nothing is charged and your wallet is not changed. Build with a test key first. Keep keys on your server. Send the key on every request:

```
Authorization: Bearer dw_test_k3m9x2abq7tz_xxxxxxxx
DeenWallet-Account-Id: acct_k3m9x2abq7tz
```

Every call needs both headers. Your Account ID is shown under Developer and is also inside every key. A key sent with a different Account ID is refused.


## Create a deposit

POST /deposits. Use your own order number as the reference. Sending the same reference again returns the same deposit, so a retry never makes a second one. amount is in SLE with up to 2 decimals (minimum 1.00). expiresInMinutes is optional (5 to 1440, default 60).

```
curl https://api.deenwallapp.com/v1/deposits \
  -H "Authorization: Bearer dw_test_k3m9x2abq7tz_xxxxxxxx" \
  -H "DeenWallet-Account-Id: acct_k3m9x2abq7tz" \
  -H "Content-Type: application/json" \
  -d '{"amount": 25.00, "reference": "ORDER-1001",
       "description": "Order 1001", "customerName": "Aminata"}'
```

The answer (201):

```
{
  "id": "6f1c...",
  "reference": "ORDER-1001",
  "currency": "SLE",
  "amount": 25.00,
  "customerFee": 0.50,
  "totalToPay": 25.50,
  "fee": 0.00,
  "net": 25.00,
  "status": "pending",
  "payUrl": "https://pay.deenwallapp.com/k3m9x2ab",
  "expiresAt": "2026-12-27T23:10:00Z",
  "livemode": true
}
```

Send your customer to payUrl. They pay on that page: with mobile money (totalToPay: the amount plus a small service fee that the customer covers), by card (a little more), or from their DeenWallet account (with a small fee on top, confirmed with their PIN in the app). status becomes completed when the payment is confirmed, and net is added to your business wallet. net is the full amount unless a fee was agreed with you. A pending deposit that is not paid in time shows as expired. A test deposit has no payUrl: finish it with the test call below.


## What the answer means

```
id            DeenWallet's own id for this deposit
reference     your order number, exactly as you sent it
currency      always SLE
amount        what you asked to collect. This is what you get
customerFee   the service fee the customer pays on top
totalToPay    amount + customerFee: what the customer pays
fee           what you pay (0.00 unless DeenWallet agreed a fee)
net           what is added to your business wallet
status        pending, completed or expired
payUrl        the payment page: send your customer here
expiresAt     after this time the page no longer accepts payment
completedAt   when it was paid (only when completed)
customerName  the name you sent, or the one the customer typed
paymentReference  DeenWallet's payment number, for support
livemode      true for a live key, false for a test key
```

pending: waiting for the customer to pay. completed: paid, the money is in your wallet. expired: nobody paid before expiresAt, nothing was charged; create a new deposit if the customer still wants to pay.

If you send customerName, the payment page does not ask the customer for their name again. If you leave it out, the page asks and the name they type is kept on the deposit and on your receipt.


## Check a deposit

```
GET /deposits/{id or reference}
GET /deposits?reference=ORDER-1001&limit=20
GET /balance
```

Lists come as {"data": [...]}. /balance gives your business wallet balance and what was collected today.


## Finish a test deposit

Only with a test key. It marks the test deposit as paid and sends your webhook, so you can test your whole flow.

```
POST /test/deposits/{id or reference}/complete
```


## Webhooks

Save your address and see your signing secret under Developer. When a deposit is paid we send a POST with a JSON body. Answer with status 200 within 8 seconds. If you do not, we try again after 1 minute, 5 minutes, 30 minutes, 2, 6, 12 and 24 hours. The same message can arrive twice, so use id to ignore repeats.

```
{
  "id": "evt-id",
  "type": "deposit.completed",
  "createdAt": "2026-12-27T22:41:00Z",
  "livemode": true,
  "data": { "id": "6f1c...", "reference": "ORDER-1001",
            "amount": 25.00, "fee": 0.00, "net": 25.00,
            "status": "completed" }
}
```

Check the signature before you trust a message. The header DeenWallet-Signature looks like t=1766875260,v1=abcd... where v1 is the HMAC-SHA256 (hex) of the time, a dot and the raw body, made with your signing secret. Reject messages older than 5 minutes.

```
const crypto = require('crypto');
function verify(rawBody, header, secret) {
  const p = Object.fromEntries(
    header.split(',').map(x => x.split('=')));
  const want = crypto.createHmac('sha256', secret)
    .update(p.t + '.' + rawBody).digest('hex');
  return want.length === p.v1.length &&
    crypto.timingSafeEqual(Buffer.from(want), Buffer.from(p.v1)) &&
    Math.abs(Date.now() / 1000 - Number(p.t)) < 300;
}
```


## Full example (Node.js)

A small server that starts a payment and receives the webhook. Put the key, Account ID and secret in environment variables, never in your page or app. The verify function is the one shown above.

```
// npm install express
const express = require('express');
const app = express();
const KEY = process.env.DW_KEY;          // dw_test_...
const ACCOUNT = process.env.DW_ACCOUNT;  // acct_...
const SECRET = process.env.DW_WEBHOOK_SECRET;

// 1. Start a payment, send the customer to payUrl
app.post('/checkout', express.json(), async (req, res) => {
  const r = await fetch('https://api.deenwallapp.com/v1/deposits', {
    method: 'POST',
    headers: {
      'Authorization': 'Bearer ' + KEY,
      'DeenWallet-Account-Id': ACCOUNT,
      'Content-Type': 'application/json'
    },
    body: JSON.stringify({
      amount: 25.00,
      reference: 'ORDER-' + req.body.orderId,
      description: 'Order ' + req.body.orderId,
      customerName: req.body.name
    })
  });
  const d = await r.json();
  if (!r.ok) return res.status(400).json(d);
  res.json({ payUrl: d.payUrl });
});

// 2. DeenWallet tells you when it is paid
app.post('/webhooks/deenwallet',
  express.raw({ type: '*/*' }), (req, res) => {
  const raw = req.body.toString();
  if (!verify(raw, req.get('DeenWallet-Signature'), SECRET)) {
    return res.sendStatus(400);
  }
  const ev = JSON.parse(raw);
  if (ev.type === 'deposit.completed') {
    // Find the order by ev.data.reference and mark it paid.
    // Do it only once: the same event can arrive again.
  }
  res.sendStatus(200);
});
app.listen(3000);
```


## Full example (Python)

```
# pip install flask requests
import hmac, hashlib, os, time, requests
from flask import Flask, request

app = Flask(__name__)
HEAD = {
    'Authorization': 'Bearer ' + os.environ['DW_KEY'],
    'DeenWallet-Account-Id': os.environ['DW_ACCOUNT'],
}

@app.post('/checkout')
def checkout():
    r = requests.post('https://api.deenwallapp.com/v1/deposits',
        headers=HEAD,
        json={'amount': 25.00, 'reference': 'ORDER-1001',
              'description': 'Order 1001', 'customerName': 'Aminata'})
    return r.json(), r.status_code   # payUrl is in the answer

@app.post('/webhooks/deenwallet')
def webhook():
    raw = request.get_data()
    head = dict(x.split('=') for x in
        request.headers['DeenWallet-Signature'].split(','))
    want = hmac.new(os.environ['DW_WEBHOOK_SECRET'].encode(),
        head['t'].encode() + b'.' + raw, hashlib.sha256).hexdigest()
    if not hmac.compare_digest(want, head['v1']) \
            or abs(time.time() - int(head['t'])) > 300:
        return '', 400
    ev = request.get_json()
    if ev['type'] == 'deposit.completed':
        pass   # mark ev['data']['reference'] as paid, once
    return '', 200
```


## Errors

Errors look like {"error": {"code": "...", "message": "..."}}.

```
400 invalid_amount, invalid_reference, invalid_expiry, invalid_request
401 missing_api_key, missing_account_id, invalid_api_key
403 account_inactive, account_not_ready, test_key_required, ip_not_allowed (you use an allowed IP list and the caller's address is not on it)
404 not_found
409 reference_already_used (same reference, different amount)
422 above_limit, daily_limit_exceeded
429 rate_limited (60 requests per 10 seconds for each key)
```


## Fees and limits

Your customers pay the service fee on top of the amount, so by default you pay nothing to receive money and nothing to withdraw. Your daily limit was set when your account was approved. Withdraw from the Wallet tab to mobile money or a bank account.


## Get paid links

No website? Use Get paid in the Business wallet tab. Choose a fixed amount or let the customer choose, then copy or share the link by WhatsApp or SMS. Every payment on the link is its own deposit with its own receipt. You can close a link at any time.


## Withdrawing your money

Withdrawals are made in the app (Business wallet, Withdraw) with your PIN, to mobile money or a bank account. They are not part of the API. Each one shows as a receipt you can open.


## Go live checklist

1. The whole flow works with a test key: create, pay (complete), webhook received, order marked paid.

2. Your webhook checks the signature and answers 200 quickly. It marks an order paid only once, even if the same message arrives twice.

3. Your key is only on your server. If it ever leaks, revoke it under Developer and make a new one.

4. Optional: add your server's address under Allowed IPs. Then only those addresses can use your keys.

5. Swap the test key for a live key. Make one small real payment and check it arrives in your wallet.


## Something not working?

401 invalid_api_key: the key is wrong, revoked, or does not belong to this Account ID. Check both headers are sent.

403 ip_not_allowed: you use Allowed IPs and this server's address is not on the list. Add it or clear the list.

The customer paid but your order is not paid: look at the deposit in Developer or call GET /deposits/{reference}. If it says completed, your webhook did not answer 200. Fix it and we keep retrying for a day.

409 reference_already_used: you sent a reference you used before with a different amount. Use a new reference for each order.

The customer says the page expired: pages stay open for the time in expiresInMinutes. Create a new deposit with a new reference.

Still stuck? Contact DeenWallet support from the Support tab and quote the deposit id or paymentReference.
