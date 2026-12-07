#!/usr/bin/env bash
set -euo pipefail

BASE_URL="${BASE_URL:-http://localhost:8080}"
PAYMENT_AMOUNT="${PAYMENT_AMOUNT:-10.00}"
PAYMENT_CURRENCY="${PAYMENT_CURRENCY:-USD}"

if [[ -z "${MERCHANT_ID:-}" || -z "${CUSTOMER_ID:-}" ||
      -z "${PAYMENT_METHOD_ID:-}" || -z "${MERCHANT_API_KEY:-}" ]]; then
  echo "Set MERCHANT_ID, CUSTOMER_ID, PAYMENT_METHOD_ID, and MERCHANT_API_KEY." >&2
  exit 2
fi

for tool in curl jq; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    printf 'Required command not found: %s\n' "$tool" >&2
    exit 2
  fi
done

if [[ ! "$MERCHANT_ID" =~ ^[0-9]+$ || ! "$CUSTOMER_ID" =~ ^[0-9]+$ || ! "$PAYMENT_METHOD_ID" =~ ^[0-9]+$ ]]; then
  echo "MERCHANT_ID, CUSTOMER_ID, and PAYMENT_METHOD_ID must be numeric." >&2
  exit 2
fi

BASE_URL="${BASE_URL%/}"
ENDPOINT="${BASE_URL}/api/v2/merchants/${MERCHANT_ID}/payment-intents"
DEMO_ID="$(date +%s)-$$"
HEADERS=(-H "X-API-Key: ${MERCHANT_API_KEY}" -H "Content-Type: application/json")

echo "Creating a merchant-scoped payment intent (simulator only)..."
CREATE_BODY="$(jq -cn \
  --argjson customerId "$CUSTOMER_ID" \
  --arg amount "$PAYMENT_AMOUNT" \
  --arg currency "$PAYMENT_CURRENCY" \
  '{customerId:$customerId, amount:$amount, currency:$currency, captureMode:"AUTO"}')"
INTENT="$(curl --fail --silent --show-error -X POST "$ENDPOINT" \
  "${HEADERS[@]}" \
  -H "Idempotency-Key: showcase-create-${DEMO_ID}" \
  -d "$CREATE_BODY")"
INTENT_ID="$(jq -er '.id' <<<"$INTENT")"
echo "Created payment intent ${INTENT_ID}:"
jq '{id, merchantId, customerId, amount, currency, status}' <<<"$INTENT"

echo "Confirming the payment intent through the simulated gateway..."
CONFIRM_BODY="$(jq -cn \
  --argjson paymentMethodId "$PAYMENT_METHOD_ID" \
  '{paymentMethodId:$paymentMethodId, attemptMetadata:"showcase-demo"}')"
RESULT="$(curl --fail --silent --show-error -X POST "${ENDPOINT}/${INTENT_ID}/confirm" \
  "${HEADERS[@]}" \
  -H "Idempotency-Key: showcase-confirm-${DEMO_ID}" \
  -d "$CONFIRM_BODY")"
jq '{id, status, amount, currency}' <<<"$RESULT"

echo "Gateway attempts:"
curl --fail --silent --show-error "${ENDPOINT}/${INTENT_ID}/attempts" \
  "${HEADERS[@]}" | jq '.'

echo "Done. This walkthrough uses synthetic gateway outcomes and does not charge money."
