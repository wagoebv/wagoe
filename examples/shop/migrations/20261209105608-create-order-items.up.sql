-- Migration 20261209105608: Create order_items table

CREATE TABLE IF NOT EXISTS order_items (
  id UUID PRIMARY KEY,
  order_id UUID NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
  product_id UUID NOT NULL REFERENCES products(id) ON DELETE CASCADE,
  quantity INTEGER DEFAULT 1 NOT NULL,
  unit_price DECIMAL(19,4),
  created_at TIMESTAMP WITH TIME ZONE NOT NULL,
  updated_at TIMESTAMP WITH TIME ZONE,
  deleted_at TIMESTAMP WITH TIME ZONE
);
--;;
CREATE INDEX IF NOT EXISTS idx_order_items_created_at ON order_items(created_at);
--;;
CREATE INDEX IF NOT EXISTS idx_order_items_order_id ON order_items(order_id);
--;;
CREATE INDEX IF NOT EXISTS idx_order_items_product_id ON order_items(product_id);
