#!/bin/bash
Q=https://127.0.0.1:9297/000000000000/load-q
ok=0; fail=0
for i in $(seq 200); do
  aws sqs send-message --queue-url "$Q" --message-body "m$i" >/dev/null 2>&1 && aws sqs receive-message --queue-url "$Q" --query 'Messages[0].ReceiptHandle' --output text >/dev/null 2>&1 && ok=$((ok+1)) || fail=$((fail+1))
done
echo "SQS send+receive ok=$ok fail=$fail"
ok=0; fail=0
for i in $(seq 200); do
  aws dynamodb put-item --table-name load-jobs --item "{\"id\":{\"S\":\"L$i\"},\"n\":{\"N\":\"$i\"}}" >/dev/null 2>&1 && ok=$((ok+1)) || fail=$((fail+1))
done
echo "DynamoDB put ok=$ok fail=$fail"
