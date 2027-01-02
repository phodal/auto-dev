function percentOf(amount, bps) {
  return Math.floor((amount * bps) / 10000);
}

export function quoteStack(lines, steps) {
  let subtotal = 0;
  for (const line of lines) {
    subtotal += line.qty * line.unitCents;
  }

  const ordered = [
    ...steps.filter((step) => step.kind === "percentOff" || step.kind === "amountOff"),
    ...steps.filter((step) => step.kind === "cap"),
    ...steps.filter((step) => step.kind === "percentFee"),
  ];

  let current = subtotal;
  const trail = [];
  for (const step of ordered) {
    if (step.kind === "percentOff") {
      current -= percentOf(current, step.bps);
    } else if (step.kind === "amountOff") {
      current -= step.cents;
    } else if (step.kind === "percentFee") {
      current += percentOf(current, step.bps);
    } else if (step.kind === "cap") {
      current = Math.min(current, step.cents);
    }
    trail.push(current);
    step.applied = current;
  }

  return { subtotal, payable: current, trail };
}
