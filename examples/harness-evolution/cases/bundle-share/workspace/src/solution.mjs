function asNumber(value) {
  return Number(value);
}

export function allocateBundle(lines, discountBps) {
  const amounts = [];
  let subtotal = 0;
  for (const line of lines) {
    const amount = asNumber(line.qty) * asNumber(line.unitCents);
    amounts.push(amount);
    subtotal += amount;
  }

  const discount = Math.round((subtotal * discountBps) / 10000);
  const payable = subtotal - discount;

  const shares = amounts.map((amount) => Math.round((payable * amount) / subtotal) || 0);
  const assigned = shares.reduce((sum, share) => sum + share, 0);
  if (shares.length > 0) {
    shares[shares.length - 1] += payable - assigned;
  }

  for (let i = 0; i < lines.length; i += 1) {
    lines[i].share = shares[i];
  }

  return { subtotal, discount, payable, shares };
}
