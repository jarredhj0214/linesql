WITH priced (oid, net) AS (
  SELECT id, gross - discount FROM demo.orders
), kept AS (
  SELECT * FROM priced WHERE net > 0
)
INSERT OVERWRITE TABLE demo.report
SELECT k.oid, k.net AS revenue
FROM kept k JOIN demo.payments p ON k.oid = p.order_id
WHERE p.state = 'OK';
