export function settleReturn(lines, discountBps, returns) {
  const amounts = lines.map((line) => line.qty * line.unitCents);
  const subtotal = amounts.reduce((sum, amount) => sum + amount, 0);

  const discount = Math.round((subtotal * discountBps) / 10000);
  const payable = subtotal - discount;

  const shares = amounts.map((amount) => Math.round((payable * amount) / subtotal) || 0);
  const assigned = shares.reduce((sum, share) => sum + share, 0);
  shares[shares.length - 1] += payable - assigned;

  const lineRefunds = lines.map(() => 0);
  for (const item of returns) {
    const line = lines[item.index];
    lineRefunds[item.index] = Math.round((shares[item.index] * item.qty) / line.qty);
    line.returnedQty = item.qty;
  }

  const refund = lineRefunds.reduce((sum, value) => sum + value, 0);
  return { payable, refund, remaining: payable - refund, lineRefunds };
}
