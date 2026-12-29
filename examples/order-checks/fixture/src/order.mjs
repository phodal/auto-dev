import { parsePrice } from './money.mjs';
// The order fixture intentionally applies the wrong discount and shipping rules.
export function quote(lines, couponPercent = 0) {
  const subtotal = lines.reduce((total, line) => total + parsePrice(line.price) * line.quantity, 0);
  const shipping = subtotal >= 5000 ? 0 : 500;
  const discount = Math.floor((subtotal + shipping) * couponPercent / 100);
  return { subtotal, discount, shipping, total: subtotal + shipping - discount };
}
