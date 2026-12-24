#!/usr/bin/env python3
"""Shared test cases for payments in several currencies (ADR-S106).

Writes android/app/src/test/resources/till-currency-vectors.json. Three programs make these sums: the server
(TillTenderService, PosRounding), the web till (till-currency.ts, retail-money.ts) and the Android till
(TillCurrencyEngine.kt). Each has a test that has to reproduce this file, so a till never shows an amount the server
would not book.

The expected results are worked out here on their own, in exact fractions and from the rules as they are written down in
docs/adr/ADR-S106-pos-multi-currency-tender.md (rules 4 and 6, section 15). They are not copied from one of the three.

    python3 tools/till-currency-vectors/generate.py          # writes the file
    python3 tools/till-currency-vectors/generate.py --check  # fails when the file is not what this script writes
"""

import json
import pathlib
import random
import sys
from fractions import Fraction as F

OUT = pathlib.Path(__file__).resolve().parents[2] / "android/app/src/test/resources/till-currency-vectors.json"


# ---------------------------------------------------------------------------------------------------------- the rules

def floor(x):
    return x.numerator // x.denominator


def half_up(x, step=F(1)):
    """`x` in whole steps, a half away from zero up (all amounts here are 0 or more)."""
    return floor(x / step + F(1, 2)) * step


def unit(decimals):
    return F(1, 10 ** decimals)


def value(amount, rate, base_decimals):
    """What an amount of another currency is worth: amount x rate, half up at the company currency's decimals."""
    return half_up(F(amount) * F(rate), unit(base_decimals))


def covering(worth, rate, ccy_decimals, base_decimals):
    """The smallest amount worth at least `worth`: it rounds up to `worth` from half a unit below it on."""
    step = unit(ccy_decimals)
    n = -floor(-(F(worth) - unit(base_decimals) / 2) / (F(rate) * step))
    assert value(n * step, rate, base_decimals) >= worth and (n < 2 or value((n - 1) * step, rate, base_decimals) < worth)
    return max(n, 1) * step


def within(worth, rate, ccy_decimals, base_decimals):
    """The largest amount worth no more than `worth`: the last one before half a unit above it."""
    step = unit(ccy_decimals)
    n = -floor(-(F(worth) + unit(base_decimals) / 2) / (F(rate) * step)) - 1
    assert value(n * step, rate, base_decimals) <= worth < value((n + 1) * step, rate, base_decimals)
    return n * step


def payable(limit, faces, decimals):
    """The largest amount not above `limit` that these notes make, the largest first."""
    left = half_up(F(limit), unit(decimals + 3))
    left = floor(left / unit(decimals)) * unit(decimals)
    if not faces:
        return left
    total = F(0)
    for face in sorted((F(f) for f in faces), reverse=True):
        count = floor(left / face)
        total += count * face
        left -= count * face
    return total


def steps(x, rule):
    """`x` as the company's cash is handed over: in whole steps, possibly nothing."""
    if not rule:
        return x
    inc = F(rule["increment"])
    if rule["mode"] == "down":
        return floor(x / inc) * inc
    if rule["mode"] == "up":
        return -floor(-x / inc) * inc
    return half_up(x, inc)


def cash(x, rule):
    """The same for something that has to be paid: never rounded down to nothing."""
    return steps(x, rule) or x


def bill(total, rule, base_decimals):
    t = half_up(F(total), unit(base_decimals))
    return cash(t, rule) if rule and rule["appliesTo"] == "all" else t


def own_cash(t):
    return t["method"] == "cash" and not t["foreign"]


def due(tenders, total, rule, base_decimals):
    """What the bill is due at when it is paid like this. Money in another currency counts at its value."""
    t = bill(total, rule, base_decimals)
    foreign = any(x["foreign"] for x in tenders)
    own = any(own_cash(x) for x in tenders)
    if not rule or not (own or foreign) or (rule["appliesTo"] == "all" and not foreign):
        return t
    other = sum((F(x["amount"]) for x in tenders if not own_cash(x)), F(0))
    rest = t - other
    if rest <= 0:
        return t
    if own:
        return other + cash(rest, rule)
    return other if steps(rest, rule) == 0 else t


def left(nxt, tenders, total, rule, base_decimals):
    """What the next payment still has to cover."""
    paid = sum((F(x["amount"]) for x in tenders), F(0))
    if tenders:
        open_ = due(tenders, total, rule, base_decimals) - paid
        if open_ <= 0:
            return open_
    if own_cash(nxt):
        return due([*tenders, {**nxt, "amount": "0"}], total, rule, base_decimals) - paid
    return bill(total, rule, base_decimals) - paid


def suggestions(case):
    """The ways to give the change: all in the company's currency, then the currency that was too much, then the others."""
    base, rule, owed = case["base"], case["rule"], F(case["changeDue"])

    def own(rest, anyway):
        return steps(rest, rule) if anyway and rest > 0 else rest

    first = own(owed, case["paidInOther"])
    out = [{"key": base["code"], "legs": [leg(base["code"], first, first, base)] if first > 0 else []}]
    over = case["overCurrency"]
    for c in sorted(case["currencies"], key=lambda c: c["code"] != over):
        if not c["allowChange"] or not c["hasDrawer"]:
            continue
        limit = within(owed, c["sell"], c["decimals"], base["decimals"])
        if c["holds"] is not None:
            limit = min(limit, max(F(0), F(c["holds"])) + F(case["cashIn"].get(c["code"], "0")))
        amount = payable(limit, c["faces"], c["decimals"])
        if amount <= 0:
            continue
        worth = value(amount, c["sell"], base["decimals"])
        rest = owed - worth
        if rest < 0:
            continue
        legs = [leg(c["code"], amount, worth, c)]
        in_own = own(rest, True)
        if in_own > 0:
            legs.append(leg(base["code"], in_own, in_own, base))
        out.append({"key": c["code"], "legs": legs})
    return out


def leg(code, amount, worth, currency):
    return {"currency": code, "amount": text(amount), "value": text(worth)}


def text(x):
    """A plain decimal without trailing zeros."""
    x = F(x)
    sign, x = ("-", -x) if x < 0 else ("", x)
    whole = x.numerator // x.denominator
    rest, digits = x - whole, ""
    while rest:
        rest *= 10
        d = rest.numerator // rest.denominator
        digits += str(d)
        rest -= d
        assert len(digits) < 12, "not a decimal"
    return sign + str(whole) + ("." + digits if digits else "")


# ---------------------------------------------------------------------------------------------------------- the cases

UGX = {"code": "UGX", "decimals": 0}
KES = {"code": "KES", "decimals": 2}
USD_NOTES = ["1", "5", "10", "20", "50", "100"]
SSP_NOTES = ["1", "5", "10", "20", "25", "50", "100", "500", "1000"]
H = {"increment": "100", "mode": "nearest", "appliesTo": "cash"}
RULES = [None, H, {**H, "mode": "down"}, {**H, "mode": "up"}, {**H, "appliesTo": "all"}, {**H, "increment": "50"},
         {**H, "increment": "500"}, {**H, "increment": "1000"}]
rnd = random.Random(20261224)


def usd(buy="3790", sell="3840", holds=None, change=True, drawer=True, faces=None):
    return {"code": "USD", "decimals": 2, "buy": buy, "sell": sell, "allowChange": change, "hasDrawer": drawer,
            "holds": holds, "faces": USD_NOTES if faces is None else faces}


def ssp(buy="0.6", sell="0.65", holds=None, change=True, drawer=True):
    return {"code": "SSP", "decimals": 2, "buy": buy, "sell": sell, "allowChange": change, "hasDrawer": drawer,
            "holds": holds, "faces": SSP_NOTES}


def values():
    fixed = [("5", 2, "3750", 0), ("22.5", 2, "3750.5", 0), ("0.01", 2, "3755", 0), ("33.33", 2, "3787.25", 0),
             ("50000", 2, "0.6", 0), ("1", 2, "0.65", 0), ("0.5", 2, "1", 0), ("0.49", 2, "1", 0), ("12.34", 2, "129.375", 2),
             ("7", 0, "0.86250001", 2), ("999999.99", 2, "3949.99999999", 0), ("0.005", 3, "3700", 0)]
    for _ in range(40):
        fixed.append((text(F(rnd.randint(1, 50000), 100)), 2, text(F(rnd.randint(300000, 420000), rnd.choice([1, 10, 100]))
                     / 100), rnd.choice([0, 0, 2])))
    return [{"amount": a, "decimals": d, "rate": r, "baseDecimals": b, "value": text(value(a, r, b))} for a, d, r, b in fixed]


def bounds():
    out = []
    picks = [("84375", "3750", 2, 0), ("120875", "3790", 2, 0), ("45000", "3900", 2, 0), ("45000", "0.6", 2, 0),
             ("1", "3900", 2, 0), ("0.05", "129.375", 2, 2), ("33000", "3950", 2, 0), ("100", "0.65", 0, 0)]
    for _ in range(40):
        picks.append((str(rnd.randint(1, 400000)), rnd.choice(["3750", "3787.25", "3900", "3949.5", "0.6", "0.625", "1.07"]),
                      rnd.choice([0, 2]), 0))
    for v, r, d, b in picks:
        out.append({"value": v, "rate": r, "decimals": d, "baseDecimals": b, "covering": text(covering(F(v), r, d, b)),
                    "within": text(within(F(v), r, d, b))})
    return out


def payables():
    out = []
    for limit, faces, d in [("22.23", USD_NOTES, 2), ("0.99", USD_NOTES, 2), ("91667", SSP_NOTES, 2), ("187.4", ["5", "20"], 2),
                            ("187.456", [], 2), ("0.004", [], 2), ("60", ["50", "20"], 0), ("4.999", ["0.25", "1"], 2)]:
        out.append({"limit": limit, "faces": faces, "decimals": d, "amount": text(payable(limit, faces, d))})
    return out


def tender(method, amount, foreign=False):
    return {"method": method, "amount": str(amount), "foreign": foreign}


def payments():
    cases = [
        # section 15: 5 USD at 3,750 and the rest by mobile money; 35 USD; 10 USD at 3,755 and the rest in shillings
        ("120875", H, [tender("cash", 18750, True), tender("mobile_money", 102125)]),
        ("120875", H, [tender("cash", 131250, True)]),
        ("120875", H, [tender("cash", 37550, True), tender("cash", 83300)]),
        ("120040", H, [tender("cash", 120000, True)]),
        ("120050", H, [tender("cash", 120000, True)]),
        ("39285", H, [tender("cash", 39300)]),
        ("40", H, [tender("cash", 40)]),
        ("40", H, [tender("cash", 0, True)]),
        ("120876", None, [tender("cash", 156000, True)]),
        ("120876.4", None, [tender("card", 120876)]),
        ("120876.5", H, [tender("card", 120877)]),
    ]
    for _ in range(110):
        total = str(rnd.choice([rnd.randint(1, 400000), rnd.randint(1, 4000) * 50, rnd.randint(1, 400) * 1000]))
        rest, tenders = int(total), []
        for _ in range(rnd.randint(0, 3)):
            kind = rnd.choice(["foreign", "foreign", "cash", "mobile_money", "card"])
            amount = rnd.randint(0, max(1, rest))
            if kind == "foreign":
                amount = int(value(F(rnd.randint(1, 60)), rnd.choice(["3750", "3755", "3790"]), 0))
            tenders.append(tender("cash" if kind == "foreign" else kind, amount, kind == "foreign"))
            rest = max(0, rest - amount)
        cases.append((total, rnd.choice(RULES), tenders))
    out = []
    for total, rule, tenders in cases:
        out.append({"total": total, "baseDecimals": 0, "rule": rule, "tenders": tenders,
                    "due": text(due(tenders, total, rule, 0)),
                    "leftInCash": text(left(tender("cash", 0), tenders, total, rule, 0)),
                    "leftOtherwise": text(left(tender("mobile_money", 0), tenders, total, rule, 0))})
    return out


def changes():
    def case(owed, currencies, over="USD", rule=H, other=True, cash_in=None, base=UGX):
        return {"base": base, "changeDue": str(owed), "overCurrency": over, "paidInOther": other, "rule": rule,
                "cashIn": cash_in or {}, "currencies": currencies}

    cases = [
        case(27900, [usd(), ssp()], cash_in={"USD": "10", "SSP": "50000"}),                        # example A
        case(289000, [usd("3790", "3840"), ssp()], cash_in={"USD": "100"}),                        # example B
        case(10375, [usd(), ssp()], cash_in={"USD": "35"}),
        case(40, [usd(), ssp()], cash_in={"USD": "32"}),
        case(33000, [usd("3900", "3950", holds="3"), ssp("0.6", "0.6", holds="60000")], cash_in={"USD": "20"}),
        case(33000, [usd("3900", "3950", holds="0"), ssp("0.6", "0.6", holds="0")], cash_in={"USD": "0"}),
        case(55000, [usd("3900", "3950", holds="-2"), ssp("0.6", "0.6")], over=None, other=False),
        case(55000, [usd(change=False), ssp(drawer=False)], over=None, other=False),
        case(35124, [usd("3900", "3950")], rule=None, cash_in={"USD": "40"}),
        case(35124, [usd("3900", "3950", faces=[])], rule=None, cash_in={"USD": "40"}),
        case("812.35", [usd("129", "130.5")], rule=None, base=KES, cash_in={"USD": "10"}),
        case("812.35", [usd("129", "130.5")], rule={"increment": "0.5", "mode": "nearest", "appliesTo": "cash"}, base=KES,
             cash_in={"USD": "10"}),
    ]
    for _ in range(60):
        buy = rnd.choice(["3750", "3790", "3900"])
        cases.append(case(rnd.randint(1, 380000),
                          [usd(buy, str(int(buy) + rnd.choice([0, 50])), holds=rnd.choice([None, "0", "7", "314"])),
                           ssp("0.6", rnd.choice(["0.6", "0.65"]), holds=rnd.choice([None, "0", "60000"]))],
                          over=rnd.choice(["USD", "SSP", None]), rule=rnd.choice(RULES), other=rnd.random() < 0.8,
                          cash_in=rnd.choice([{}, {"USD": "20"}, {"USD": "100", "SSP": "500"}])))
    for c in cases:
        c["suggestions"] = suggestions(c)
    return cases


def main():
    doc = {
        "about": "Shared by server, web and Android tests. Written by tools/till-currency-vectors/generate.py; do not edit.",
        "values": values(), "bounds": bounds(), "payables": payables(), "payments": payments(), "changes": changes(),
    }
    lines = ["{", '  "about": ' + json.dumps(doc["about"]) + ","]
    sections = [k for k in doc if k != "about"]
    for k in sections:
        rows = ",\n".join("    " + json.dumps(c) for c in doc[k])
        lines.append(f'  "{k}": [\n{rows}\n  ]' + ("," if k != sections[-1] else ""))
    out = "\n".join([*lines, "}", ""])
    if "--check" in sys.argv:
        sys.exit(0 if OUT.read_text() == out else f"{OUT} is not what this script writes")
    OUT.write_text(out)
    print({k: len(doc[k]) for k in sections}, len(out), "bytes")


if __name__ == "__main__":
    main()
