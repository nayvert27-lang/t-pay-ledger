-- System accounts (may go negative: they are the counterparties of money entering the system)
-- and one merchant account per category.
INSERT INTO accounts (id, type, category, account_number, name, currency, balance, version) VALUES
  ('00000000-0000-0000-0000-000000000001', 'SYSTEM',   NULL,           'SYS-EXTERNAL',       'Top-up gateway', 'RUB', 0, 0),
  ('00000000-0000-0000-0000-000000000002', 'SYSTEM',   NULL,           'SYS-CASHBACK',       'Cashback pool',  'RUB', 0, 0),
  ('00000000-0000-0000-0000-000000000011', 'MERCHANT', 'SUPERMARKETS', 'MERCH-SUPERMARKETS', 'Supermarkets',   'RUB', 0, 0),
  ('00000000-0000-0000-0000-000000000012', 'MERCHANT', 'CAFES',        'MERCH-CAFES',        'Cafes',          'RUB', 0, 0),
  ('00000000-0000-0000-0000-000000000013', 'MERCHANT', 'TAXI',         'MERCH-TAXI',         'Taxi',           'RUB', 0, 0),
  ('00000000-0000-0000-0000-000000000014', 'MERCHANT', 'TECH',         'MERCH-TECH',         'Tech',           'RUB', 0, 0);
