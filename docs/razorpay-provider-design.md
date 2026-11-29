# Razorpay provider plug-in — design (Phase 1)

**Goal:** real payments through Razorpay in **test mode**, alongside the existing simulator. All of PayShield's guarantees apply unchanged: the health check, idempotent pay, exactly-once credit, monotonic state and reconciliation.

**Status:** proposed, awaiting approval. Verified against the live test account (2026-11-29):
- `POST /v1/orders` with `{"amount":100,"currency":"INR","receipt":…}` → `status: created`, `amount_due: 100`, `attempts: 0`.
- `GET /v1/orders/{id}/payments` → an empty `collection` until the customer pays.

## 1. How a Razorpay payment differs from the simulator

The simulator charges on the server when PayShield calls it. Razorpay needs the **customer** to approve the payment in Razorpay Checkout (UPI app, card OTP or netbanking page). So "initiate" creates a Razorpay **order** and the browser completes it.

```
Customer      Browser (topup page)        PayShield app                Razorpay
   | Pay ──────────▶ POST /pay ───────────▶ attempt saved, then
   |                                        initiate(): POST /v1/orders ─────────▶ order_X (created)
   |                ◀── { checkout: order_X, key_id } ◀── Accepted(order_X, PENDING)
   |   Razorpay Checkout opens (order_X) ───────────────────────────────────────────▶ UPI / card / netbanking
   |                ◀────────────── handler: payment_id, order_id, signature ◀──────────────────
   |                POST /topups/{id}/razorpay/confirm ─▶ verify HMAC(order_id|payment_id, key_secret)
   |                                        then LOOKUP (GET /v1/orders/order_X/payments) ─▶ captured?
   |                                        settle → credit exactly once
   |                                        ◀──────── webhook payment.captured (X-Razorpay-Signature) ──
   |                                        verify HMAC(raw body, webhook_secret) → inbox → settle (dedupe)
   |                                        reconciliation: lookup again if neither arrived
```

**Truthfulness rule (unchanged): the browser's success callback never credits on its own.** A valid checkout signature only proves the browser talked to Razorpay. The credit happens when Razorpay itself says the payment is **captured**, either through the server-side lookup or through a signed webhook.

## 2. Components

| Component | What it does | New / changed |
|---|---|---|
| `RazorpayPaymentProvider implements PaymentProvider` | `initiate` = create an order (`receipt` = attempt id, `notes.merchantReference`, amount in paise, INR). `lookup` = find the order by stored reference/receipt, then list its payments and map them to a snapshot. Probes = timed `GET /v1/orders?count=1`. Same rules as the simulator adapter: never throws on network or provider failures, rejects calls inside a DB transaction, fixed timeouts, no redirects followed. | new |
| `RazorpayStatusMapping` | Maps Razorpay payments to PayShield state (table below). | new |
| `CheckoutSignatureVerifier` | HMAC-SHA256 over `order_id + "\|" + payment_id` with the **key secret**, compared in constant time. | new |
| `RazorpayWebhookAdapter` | Verifies `X-Razorpay-Signature` (HMAC-SHA256 of the **raw body** with the **webhook secret**, a different secret from the key secret). Event id comes from `x-razorpay-event-id`. Parses `payment.captured`, `payment.failed`, `order.paid` and `refund.processed` into the existing inbox. | new |
| `WebhookController` / `WebhookInbox` | Move from "simupi only" to per-provider adapters selected by `/api/v1/webhooks/{provider}`. Storage, dedupe (`provider, event_id`), claim, settle and quarantine stay exactly as they are. | changed |
| `ProviderRegistry` | Chooses the provider for a new attempt (Phase 1: the customer picks one, `payshield.provider.default` otherwise). Each attempt keeps its `provider` column, so lookups and reconciliation always go to the right adapter. | new |
| Topup page (Screen 3) | After Pay, if the attempt's provider is Razorpay, opens Checkout with `order_id` and the public `key_id`, then posts the handler result to `/confirm`. Cancel and failure leave the attempt pending, and the page shows "verifying" as today. | changed |
| CSP | Topup page only: allow Razorpay's script and frame origins. Exact list verified in the browser (Razorpay doesn't publish one). | changed |

## 3. State mapping (provider truth → PayShield)

| Razorpay says | PayShield provider status | Credit? |
|---|---|---|
| order `created`, no payments | `PENDING` (waiting for the customer) | no |
| payment `authorized` (not captured yet) | `PENDING` | no (only captured money counts) |
| payment `captured` with amount = intent amount | `SUCCEEDED` | **yes, exactly once** |
| payment `captured` with a different amount | quarantine, `UNDER_REVIEW` (existing mismatch path) | never automatically |
| only `failed` payments and the top-up has expired | `FAILED` (no money moved; an authorized-but-uncaptured payment is auto-refunded by Razorpay) | no |
| `refunded` / `refund.processed` | recovery `REFUNDED` (existing compensating-entry path) | reversal, once |

Late or out-of-order events (an `authorized` arriving after `captured`) can never downgrade a success: the existing monotonic transition rules apply.

## 4. Configuration and secrets

| Variable | Where | Notes |
|---|---|---|
| `RAZORPAY_KEY_ID` | `.env`, Render | Public key id; also sent to the browser for Checkout |
| `RAZORPAY_KEY_SECRET` | `.env`, Render | Server only; never sent to the browser or logged |
| `RAZORPAY_WEBHOOK_SECRET` | `.env`, Render | Created when the webhook is added in Razorpay's dashboard (URL `https://<app>/api/v1/webhooks/razorpay`) |

Startup fails fast if Razorpay is enabled but a secret is missing. `.env.example` gets placeholders only, and `render.yaml` gets `sync: false` entries.

## 5. Tests (test-first)

- **Unit:**
  - the status mapping table, row by row;
  - checkout-signature and webhook-signature verification (good, tampered, wrong secret, stale);
  - mapping provider errors to Rejected, Indeterminate or Unavailable.
- **IT, with WireMock as Razorpay:**
  - create order → confirm with a valid signature → lookup `captured` → credited once;
  - the webhook arriving first, second or twice → still one credit;
  - a forged signature is refused;
  - an amount mismatch is quarantined;
  - a timeout on order creation → `VERIFYING` → reconciliation;
  - a refund → reversal once.
- **Live, against the real test account (manual, Playwright):**
  - UPI `success@razorpay` → completed;
  - `failure@razorpay` → failed with no credit;
  - a test card → completed;
  - the webhook delivered to the Render URL and applied once.

## 6. Out of scope for Phase 1
Merchant API keys and outbound merchant webhooks (Phase 2), the embeddable widget (Phase 3) and health-based routing (Phase 4). Live (non-test) keys need Razorpay KYC and are not part of this project.
