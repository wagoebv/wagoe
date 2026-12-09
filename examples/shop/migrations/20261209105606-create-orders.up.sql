-- Migration 20261209105606: Create orders table

CREATE TABLE IF NOT EXISTS orders (
  id UUID PRIMARY KEY,
  number VARCHAR(255) NOT NULL,
  customer_email VARCHAR(255) NOT NULL,
  total DECIMAL(19,4),
  status VARCHAR(50) DEFAULT 'placed' NOT NULL,
  created_at TIMESTAMP WITH TIME ZONE NOT NULL,
  updated_at TIMESTAMP WITH TIME ZONE,
  deleted_at TIMESTAMP WITH TIME ZONE
);
--;;
CREATE INDEX IF NOT EXISTS idx_orders_created_at ON orders(created_at);
