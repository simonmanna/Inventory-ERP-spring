"""Master data for the MENA Granite demo company (fictional contact details, illustrative prices in UGX).

Price levels follow the MENA group demo (tools/demo-data/mena/data.py: the owner's October 2026 sheets marked up
10-30 %). Costs are illustrative. Product list = the client's five product sheets (granite, aggregate, blocks and
pavement, ready-mix, sand) and their services.
"""

COMPANY = {
    "code": "MENA", "name": "MENA Granite Ltd", "timezone": "Africa/Kampala", "currency": "UGX",
    "address": "Plot 12, Entebbe Road, Namasuba, Kampala, Uganda", "phone": "+256 700 000 101",
    "email": "info@menagranite.test", "tin": "1000000000",
}

# email local part, first, last, role (template or "Administrator" / custom), job title, department, branch code
STAFF = [
    ("admin", "Joseph", "Mukasa", "Administrator", "General Manager", "Management", "MAIN"),
    ("sales.manager", "Sarah", "Nakato", "Sales Manager", "Sales Manager", "Sales", "MAIN"),
    ("brian.okello", "Brian", "Okello", "Salesperson", "Sales Executive - Granite", "Sales", "SHOW"),
    ("grace.atim", "Grace", "Atim", "Salesperson", "Sales Executive - Aggregates & Blocks", "Sales", "MAIN"),
    ("accounts", "Esther", "Nabirye", "Accountant", "Accountant", "Finance", "MAIN"),
    ("finance", "David", "Kato", "Finance Manager", "Finance Manager", "Finance", "MAIN"),
    ("ar.clerk", "Ritah", "Namubiru", "AR Clerk", "Cashier / Receivables Clerk", "Finance", "MAIN"),
    ("stores", "Isaac", "Mugisha", "Storekeeper", "Storekeeper", "Stores & Yard", "MAIN"),
    ("dispatch", "Peter", "Ochieng", "Dispatcher", "Dispatch & Transport Officer", "Logistics", "MAIN"),
    ("production", "Moses", "Ssekandi", "Production Supervisor", "Block Plant & Cutting Supervisor", "Production",
     "MAIN"),
]
# HR-only staff (no system login)
WORKERS = [
    ("Henry", "Wasswa", "Machine Operator - Cutting", "Production"),
    ("Agnes", "Akello", "Polisher / Molding Technician", "Production"),
    ("Samuel", "Tumwine", "Block Machine Operator", "Production"),
    ("Robert", "Kizza", "Truck Driver", "Logistics"),
    ("Fred", "Byaruhanga", "Truck Driver", "Logistics"),
    ("Juliet", "Namatovu", "Showroom Attendant", "Sales"),
]
DEPARTMENTS = ["Management", "Sales", "Finance", "Stores & Yard", "Logistics", "Production"]

# Custom roles: name -> permissions (the shipped templates have no storekeeper or production role)
CUSTOM_ROLES = {
    "Storekeeper": ("Receives, counts, moves and issues stock at the yard and showroom", [
        "product:read", "uom:read", "partner:read", "inventory:read", "inventory:move", "inventory:replenish",
        "inventory_location:read", "inventory_doc:create", "inventory_doc:read", "inventory_doc:update",
        "inventory_count:read", "inventory_count:count", "inventory_count:submit", "goods_receipt:create",
        "goods_receipt:read", "goods_receipt:post", "sales:order:read", "sales:delivery:read",
        "sales:delivery:write", "sales:delivery:dispatch", "sales:delivery:confirm"]),
    "Production Supervisor": ("Block plant, cutting and molding: BOMs, production orders and stock", [
        "product:read", "uom:read", "inventory:read", "inventory:move", "inventory_location:read",
        "inventory_doc:create", "inventory_doc:read", "bom:read", "bom:create", "bom:update", "bom:activate",
        "production_order:read", "production_order:create", "production_order:start", "production_order:complete",
        "production_request:read", "production_request:create", "production_request:submit", "production_plan:read",
        "production:report", "work_center:read", "work_order:read", "work_order:manage", "routing:read",
        "sales:order:read"]),
}

# Finance Manager approves valuation changes and opening balances (the maker is the admin or storekeeper)
FINANCE_MANAGER_EXTRA = ["inventory_valuation:read", "inventory_valuation:post", "opening_balance:read",
                         "opening_balance:post"]

# SHOW was the Ntinda showroom until 2026-12-22; the owner chose to rename it to Kabalagala (step `branches`).
BRANCHES = [("MAIN", "Namasuba Head Office & Yard"), ("SHOW", "Kabalagala Granite Showroom")]
# code, name, type, branch. The first is the default sales warehouse.
LOCATIONS = [("YARD", "Namasuba Main Yard", "warehouse", "MAIN"),
             ("FACT", "Namasuba Block Plant & Cutting Floor", "production", "MAIN"),
             ("SHOW", "Kabalagala Showroom Floor", "warehouse", "SHOW")]

# GL accounts added on top of the bootstrap chart: code, name, category key, parent code
ACCOUNTS = [
    ("1210", "Stanbic Bank - Current Account", "bank", "1000"),
    ("1220", "Centenary Bank - Collections", "bank", "1000"),
    ("1610", "Plant & Machinery", "non_current_asset", "1000"),
    ("1620", "Trucks & Motor Vehicles", "non_current_asset", "1000"),
    ("3010", "Share Capital", "equity", "3000"),
    ("4110", "Granite Sales", "revenue", "4000"),
    ("4120", "Aggregate & Sand Sales", "revenue", "4000"),
    ("4130", "Block & Pavement Sales", "revenue", "4000"),
    ("4140", "Ready-Mix Concrete Sales", "revenue", "4000"),
    ("4150", "Transport, Cutting & Molding Income", "revenue", "4000"),
    ("6110", "Electricity & Water", "operating_expense", "5000"),
    ("6120", "Rent", "operating_expense", "5000"),
    ("6150", "Security", "operating_expense", "5000"),
    ("6180", "Office & Admin", "operating_expense", "5000"),
    ("6190", "Marketing & Advertising", "operating_expense", "5000"),
]
BANKS = [("1210", "Stanbic Current", "Stanbic Bank Uganda", "9030000000001"),
         ("1220", "Centenary Collections", "Centenary Bank", "3100000000002")]
EXPENSE_CATEGORIES = [("6110", "Electricity & Water"), ("6120", "Rent"), ("6150", "Security"),
                      ("6180", "Office & Admin"), ("6190", "Marketing & Advertising")]
PAYMENT_TERMS = [("CASH", "Cash before delivery", 0), ("NET7", "7 days", 7), ("NET30", "30 days", 30)]

# category -> income account code
CATEGORIES = {"Granite": "4110", "Aggregates": "4120", "Sand": "4120", "Blocks & Pavement": "4130",
              "Ready-Mix Concrete": "4140", "Services": "4150"}

GRANITE_COLOURS = [  # name, chip colour, product code, image, price per m2 (20 mm), cost per m2
    ("Royal Red", "#9B2D20", "GRN-RR", "royal-red", 110000, 62000),
    ("Dragon Fire", "#B4533A", "GRN-DF", "dragon-fire", 120000, 70000),
    ("Viscount White", "#D9D6CF", "GRN-VW", "viscount-white", 265000, 165000),
    ("Gray Wave", "#6B7280", "GRN-GW", "gray-wave", 175000, 110000),
    ("Spotted Green", "#4D6B5A", "GRN-SG", "spotted-green", 150000, 85000),
    ("Spotted Black with Brown", "#3B2A22", "GRN-SBB", "spotted-black-brown", 125000, 72000),
    ("Spotted Green / Black", "#2F3B33", "GRN-SGB", "spotted-green-black", 165000, 98000),
]

# Variant attributes: name -> (display type, [(value, colour)])
ATTRIBUTES = {
    "Granite Colour": ("color", [(n, c) for n, c, *_ in GRANITE_COLOURS]),
    "Slab Thickness": ("pills", [("20 mm", None), ("30 mm", None)]),
    "Skirting Height": ("pills", [("10 cm", None), ("15 cm", None)]),
    "Stone Dust Grade": ("pills", [("0-5 mm", None), ("0-8 mm", None), ("0-10 mm", None)]),
    "Aggregate Size": ("pills", [("10-14 mm", None), ("14-20 mm", None), ("14-25 mm", None), ("14-27 mm", None)]),
    "Block Size": ("pills", [("4 inch", None), ("6 inch", None), ("8 inch", None)]),
    "Paver Thickness": ("pills", [("60 mm", None), ("80 mm", None)]),
    "Paver Colour": ("color", [("Grey", "#808080"), ("Red", "#963C30"), ("Charcoal", "#3F3F3F")]),
    "Concrete Grade": ("pills", [("C20", None), ("C25", None), ("C30", None)]),
    "Slab Depth": ("pills", [("100 mm", None), ("150 mm", None)]),
    "Delivery Zone": ("select", [("Within 10 km", None), ("10-25 km", None), ("25-50 km", None),
                                 ("Upcountry (50 km+)", None)]),
    "Molding Profile": ("select", [("Straight polish", None), ("Bevel", None), ("Half bullnose", None),
                                   ("Full bullnose", None), ("Ogee", None)]),
}

DESCRIPTIONS = {
    "granite": "Polished granite, sold per m² (pieces x length x width). Choose the thickness.",
}


def products():
    """Product specs. units: [(uom code, factor = base units per this unit, sales?, purchase?)]."""
    out = []
    for colour, _, code, img, price, cost in GRANITE_COLOURS:
        out.append(dict(code=code, name=f"Granite - {colour}", cat="Granite", img=img, type="stockable", uom="M2",
                        price=price, cost=cost, sizing=("area", 2.8, 1.6, None),
                        units=[("RM", 0.6, True, False)],
                        lines=[("Slab Thickness", [("20 mm", 0), ("30 mm", 45000)])],
                        desc=f"{colour} granite, polished. Sold per m² (pieces x length x width) or per running "
                             f"metre of a 60 cm worktop strip. Choose 20 or 30 mm."))
    out += [
        dict(code="GRN-SKT", name="Granite Skirting", cat="Granite", img="skirting", type="stockable", uom="RM",
             price=32000, cost=12000, sizing=("length", 2.4, None, None), units=[],
             lines=[("Granite Colour", [(n, 0 if n != "Viscount White" else 8000) for n, *_ in GRANITE_COLOURS]),
                    ("Skirting Height", [("10 cm", 0), ("15 cm", 8000)])],
             desc="Polished granite skirting in every colour. Sold per running metre (Rm)."),
        # aggregates (base tonne, also per m3)
        dict(code="AGG-DUST", name="Stone Dust", cat="Aggregates", img="aggregate", type="stockable", uom="TON",
             price=36000, cost=19000, units=[("M3", 1.6, True, True)],
             lines=[("Stone Dust Grade", [("0-5 mm", 2000), ("0-8 mm", 0), ("0-10 mm", 1000)])],
             desc="Quarry stone dust for blocks, pavers and plaster. Sold per tonne or per m³ (1 m³ = 1.6 t)."),
        dict(code="AGG-STONE", name="Aggregate", cat="Aggregates", img="aggregate", type="stockable", uom="TON",
             price=38000, cost=21000, units=[("M3", 1.5, True, True)],
             lines=[("Aggregate Size", [("10-14 mm", 4000), ("14-20 mm", 3000), ("14-25 mm", 0), ("14-27 mm", 0)])],
             desc="Crushed granite aggregate for concrete and roads. Sold per tonne or per m³ (1 m³ = 1.5 t)."),
        dict(code="AGG-HARD", name="Hardcore", cat="Aggregates", img="aggregate", type="stockable", uom="TON",
             price=36000, cost=16000, units=[("M3", 1.6, True, True)], lines=[],
             desc="Hardcore for foundations and road base. Sold per tonne or per m³ (1 m³ = 1.6 t)."),
        # blocks and pavement
        dict(code="BLK-HOL", name="Hollow Block", cat="Blocks & Pavement", img="hollow-block", type="stockable",
             uom="UNIT", price=1800, cost=1050, units=[("M2", 10, True, False)],
             lines=[("Block Size", [("4 inch", 0), ("6 inch", 500), ("8 inch", 1000)])], fractional=False,
             desc="Hollow concrete block, 450 x 225 mm face. Sold per piece, or per m² of wall (10 pieces per m²)."),
        dict(code="BLK-SOL", name="Solid Block", cat="Blocks & Pavement", img="solid-block", type="stockable",
             uom="UNIT", price=2300, cost=1350, units=[("M2", 10, True, False)],
             lines=[("Block Size", [("4 inch", 0), ("6 inch", 600), ("8 inch", 1300)])], fractional=False,
             desc="Solid concrete block, 450 x 225 mm face. Sold per piece, or per m² of wall (10 pieces per m²)."),
        dict(code="PAV", name="Pavement", cat="Blocks & Pavement", img="pavement", type="stockable", uom="M2",
             price=38000, cost=24000, sizing=("area", 1.0, 1.0, None), units=[("UNIT", 0.025, True, False)],
             lines=[("Paver Thickness", [("60 mm", 0), ("80 mm", 7000)]),
                    ("Paver Colour", [("Grey", 0), ("Red", 3000), ("Charcoal", 3000)])],
             desc="Interlocking concrete pavers. Sold per m² (length x width) or per piece (40 pieces per m²)."),
        # ready-mix (made to order, no stock) and sand
        dict(code="RMX", name="Ready-Mix Concrete", cat="Ready-Mix Concrete", img="ready-mix", type="consumable",
             uom="M2", price=52000, cost=36000, sizing=("area", 1.0, 1.0, None), units=[],
             lines=[("Concrete Grade", [("C20", 0), ("C25", 4000), ("C30", 9000)]),
                    ("Slab Depth", [("100 mm", 0), ("150 mm", 26000)])],
             desc="Ready-mix concrete placed per m² of slab (length x width) at the chosen depth and grade."),
        dict(code="SND-WHT", name="White Sand", cat="Sand", img="white-sand", type="stockable", uom="TON",
             price=45000, cost=30000, units=[("M3", 1.6, True, True)], lines=[],
             desc="Washed white sand for plaster and blocks. Sold per tonne or per m³ (1 m³ = 1.6 t)."),
        # services
        dict(code="SRV-TRN", name="Transport", cat="Services", img="transport", type="service", uom="TRIP",
             price=90000, cost=0, units=[],
             lines=[("Delivery Zone", [("Within 10 km", 0), ("10-25 km", 60000), ("25-50 km", 160000),
                                       ("Upcountry (50 km+)", 410000)])],
             desc="Delivery of granite, blocks, aggregates and sand, per truck trip, priced by zone."),
        dict(code="SRV-CUT", name="Cutting", cat="Services", img="cutting", type="service", uom="RM",
             price=8000, cost=0, sizing=("length", 1.0, None, None), units=[],
             lines=[("Slab Thickness", [("20 mm", 0), ("30 mm", 3000)])],
             desc="Granite cutting to size, per running metre of cut."),
        dict(code="SRV-MLD", name="Molding", cat="Services", img="molding", type="service", uom="RM",
             price=12000, cost=0, sizing=("length", 1.0, None, None), units=[],
             lines=[("Molding Profile", [("Straight polish", -4000), ("Bevel", 0), ("Half bullnose", 3000),
                                         ("Full bullnose", 6000), ("Ogee", 13000)])],
             desc="Edge molding and polishing, per running metre, by profile."),
    ]
    return out


# Opening stock: (product code, {attribute: value} or None, location code, quantity, unit cost or None = product cost)
def opening_stock():
    out = []
    qty20 = {"GRN-RR": 120, "GRN-DF": 90, "GRN-VW": 25, "GRN-GW": 40, "GRN-SG": 60, "GRN-SBB": 110, "GRN-SGB": 80}
    for colour, _, code, _, _, cost in GRANITE_COLOURS:
        out.append((code, {"Slab Thickness": "20 mm"}, "YARD", qty20[code], cost))
        out.append((code, {"Slab Thickness": "30 mm"}, "YARD", 20, cost + 26000))
        out.append((code, {"Slab Thickness": "20 mm"}, "SHOW", 15, cost))
    for colour, *_ in GRANITE_COLOURS:
        out.append(("GRN-SKT", {"Granite Colour": colour, "Skirting Height": "10 cm"}, "YARD", 80, 12000))
        out.append(("GRN-SKT", {"Granite Colour": colour, "Skirting Height": "10 cm"}, "SHOW", 20, 12000))
    for g, q in (("0-5 mm", 600), ("0-8 mm", 400), ("0-10 mm", 300)):
        out.append(("AGG-DUST", {"Stone Dust Grade": g}, "YARD", q, 19000))
    for s, q in (("10-14 mm", 450), ("14-20 mm", 500), ("14-25 mm", 700), ("14-27 mm", 350)):
        out.append(("AGG-STONE", {"Aggregate Size": s}, "YARD", q, 21000))
    out.append(("AGG-HARD", None, "YARD", 800, 16000))
    for s, q, c in (("4 inch", 6000, 1050), ("6 inch", 9000, 1250), ("8 inch", 7500, 1500)):
        out.append(("BLK-HOL", {"Block Size": s}, "YARD", q, c))
    for s, q, c in (("4 inch", 2000, 1350), ("6 inch", 3000, 1650), ("8 inch", 1500, 2000)):
        out.append(("BLK-SOL", {"Block Size": s}, "YARD", q, c))
    for t, col, q in (("60 mm", "Grey", 400), ("60 mm", "Red", 150), ("80 mm", "Grey", 300), ("80 mm", "Red", 100),
                      ("80 mm", "Charcoal", 80)):
        out.append(("PAV", {"Paver Thickness": t, "Paver Colour": col}, "YARD", q, 24000 if t == "60 mm" else 28500))
    out.append(("SND-WHT", None, "YARD", 250, 30000))
    return out


# code, name, customer?, supplier?, term, phone, email, company?
PARTNERS = [
    ("C-WALKIN", "Walk-in Customer", True, False, "CASH", None, None, False),
    ("C-CANAN", "Canan Developers Ltd", True, False, "NET30", "+256 700 000 201", "procurement@canan.test", True),
    ("C-ZERI", "Zeri Construction Co.", True, False, "NET30", "+256 700 000 202", "accounts@zeri.test", True),
    ("C-FIDEL", "Fidel Hardware & Building Supplies", True, False, "NET7", "+256 700 000 203", None, True),
    ("C-PAUL", "Paul Ssemanda", True, False, "CASH", "+256 700 000 204", None, False),
    ("C-KABS", "Kabalagala Homes Ltd", True, False, "NET30", "+256 700 000 205", "info@kabhomes.test", True),
    ("S-CEM", "Lakeside Cement Supplies (Demo)", False, True, "NET30", "+256 700 000 301", None, True),
    ("S-SAND", "Lake Victoria Sand Dealers (Demo)", False, True, "NET7", "+256 700 000 302", None, True),
    ("S-FUEL", "Kampala Fuel Depot (Demo)", False, True, "NET30", "+256 700 000 303", None, True),
    ("S-TOOLS", "Stone Tools & Abrasives (Demo)", False, True, "NET30", "+256 700 000 304", None, True),
]

# Opening cash and bank (debit) against Owner's Capital; opening receivables and payables
OPENING_CASH = {"1210": 85000000, "1220": 24000000, "1100": 3500000}
OPENING_AR = {"C-CANAN": 18400000, "C-ZERI": 7250000}
OPENING_AP = {"S-CEM": 12600000, "S-FUEL": 4300000}


# Posted sales for the dashboard: key, day offset, customer, invoice payment mode, lines, payments.
# Line: (product code, quantity or size dict, unit or None, {attribute: value}). Payment: (day offset, method,
# account code, share of the invoice total). Stock goods are sold only from day 0: opening stock is dated on the day
# the demo was seeded, so earlier sales are services and ready-mix (no stock).
SALES = [
    ("S01", -29, "C-KABS", "credit", [("RMX", {"pieces": 1, "length": 12.0, "width": 8.0}, None,
                                       {"Concrete Grade": "C25", "Slab Depth": "150 mm"}),
                                      ("SRV-TRN", 2, None, {"Delivery Zone": "10-25 km"})],
     [(-21, "bank", "1210", 1.0)]),
    ("S02", -26, "C-CANAN", "credit", [("SRV-CUT", {"pieces": 1, "length": 24.0}, None, {"Slab Thickness": "30 mm"}),
                                       ("SRV-MLD", {"pieces": 1, "length": 24.0}, None,
                                        {"Molding Profile": "Full bullnose"}),
                                       ("SRV-TRN", 1, None, {"Delivery Zone": "Within 10 km"})],
     [(-18, "bank", "1220", 1.0)]),
    ("S03", -23, "C-PAUL", "mobile_money", [("RMX", {"pieces": 1, "length": 6.0, "width": 5.0}, None,
                                             {"Concrete Grade": "C20", "Slab Depth": "100 mm"}),
                                            ("SRV-TRN", 1, None, {"Delivery Zone": "Within 10 km"})],
     [(-23, "mobile_money", "MOMO-MTN", 1.0)]),
    ("S04", -20, "C-ZERI", "credit", [("SRV-TRN", 6, None, {"Delivery Zone": "25-50 km"})],
     [(-10, "bank", "1210", 0.5)]),
    ("S05", -16, "C-FIDEL", "credit", [("SRV-TRN", 3, None, {"Delivery Zone": "Within 10 km"}),
                                       ("SRV-CUT", {"pieces": 1, "length": 40.0}, None, {"Slab Thickness": "20 mm"})],
     [(-12, "bank", "1220", 1.0)]),
    ("S06", -13, "C-KABS", "credit", [("RMX", {"pieces": 1, "length": 15.0, "width": 10.0}, None,
                                       {"Concrete Grade": "C30", "Slab Depth": "150 mm"}),
                                      ("SRV-TRN", 3, None, {"Delivery Zone": "10-25 km"})], []),
    ("S07", -9, "C-CANAN", "credit", [("SRV-MLD", {"pieces": 1, "length": 18.0}, None, {"Molding Profile": "Ogee"}),
                                      ("SRV-MLD", {"pieces": 1, "length": 30.0}, None,
                                       {"Molding Profile": "Half bullnose"})],
     [(-5, "bank", "1210", 1.0)]),
    ("S08", -6, "C-WALKIN", "mobile_money", [("SRV-CUT", {"pieces": 1, "length": 6.0}, None,
                                              {"Slab Thickness": "20 mm"}),
                                             ("SRV-MLD", {"pieces": 1, "length": 6.0}, None,
                                              {"Molding Profile": "Straight polish"})],
     [(-6, "mobile_money", "MOMO-MTN", 1.0)]),
    ("S09", -2, "C-ZERI", "credit", [("RMX", {"pieces": 1, "length": 20.0, "width": 6.0}, None,
                                      {"Concrete Grade": "C25", "Slab Depth": "100 mm"}),
                                     ("SRV-TRN", 3, None, {"Delivery Zone": "10-25 km"})], []),
    # today: stock goods
    ("S10", 0, "C-FIDEL", "credit", [("BLK-HOL", 1500, None, {"Block Size": "6 inch"}),
                                     ("BLK-HOL", 1000, None, {"Block Size": "4 inch"}),
                                     ("SND-WHT", 10, None, {}),
                                     ("SRV-TRN", 2, None, {"Delivery Zone": "Within 10 km"})],
     [(0, "bank", "1220", 1.0)]),
    ("S11", 0, "C-CANAN", "credit", [("GRN-RR", {"pieces": 2, "length": 3.0, "width": 0.6}, None,
                                      {"Slab Thickness": "30 mm"}),
                                     ("GRN-VW", {"pieces": 1, "length": 2.4, "width": 0.6}, None,
                                      {"Slab Thickness": "20 mm"}),
                                     ("GRN-SKT", {"pieces": 15, "length": 2.4}, None,
                                      {"Granite Colour": "Royal Red", "Skirting Height": "10 cm"}),
                                     ("SRV-CUT", {"pieces": 1, "length": 8.4}, None, {"Slab Thickness": "30 mm"}),
                                     ("SRV-MLD", {"pieces": 1, "length": 8.4}, None,
                                      {"Molding Profile": "Full bullnose"})],
     [(0, "bank", "1210", 0.5)]),
    ("S12", 0, "C-ZERI", "credit", [("AGG-STONE", 40, None, {"Aggregate Size": "14-25 mm"}),
                                    ("AGG-DUST", 15, "M3", {"Stone Dust Grade": "0-5 mm"}),
                                    ("AGG-HARD", 30, None, {}),
                                    ("SRV-TRN", 3, None, {"Delivery Zone": "25-50 km"})], []),
    ("S13", 0, "C-WALKIN", "mobile_money", [("GRN-SG", {"pieces": 1, "length": 2.4, "width": 0.6}, None,
                                             {"Slab Thickness": "20 mm"}),
                                            ("SRV-CUT", {"pieces": 1, "length": 3.0}, None,
                                             {"Slab Thickness": "20 mm"})],
     [(0, "mobile_money", "MOMO-MTN", 1.0)]),
    ("S14", 0, "C-PAUL", "credit", [("PAV", {"pieces": 1, "length": 8.0, "width": 6.0}, None,
                                     {"Paver Thickness": "80 mm", "Paver Colour": "Grey"}),
                                    ("BLK-SOL", 300, None, {"Block Size": "8 inch"})],
     [(0, "bank", "1220", 1.0)]),
    ("S15", 0, "C-KABS", "credit", [("GRN-DF", {"pieces": 4, "length": 2.8, "width": 1.6}, None,
                                     {"Slab Thickness": "20 mm"}),
                                    ("GRN-GW", {"pieces": 2, "length": 2.8, "width": 1.6}, None,
                                     {"Slab Thickness": "30 mm"})], []),
]


# ------------------------------------------------------------------------------------- additions of 2026-12-22
# Owner, 2026-12-22: employees Daniel and Alena with full admin rights, both salespeople; branches Namasuba and
# Kabalagala with stock and sales; supplier "Market". Steps `team`, `branches`, `suppliers`, `branch_sales`.

# email local part, first name, last name (None: the owner gave first names only), role, job title, department,
# branch code, employee code. Codes are explicit: the `staff` step numbers STAFF + WORKERS by position.
NEW_STAFF = [
    ("daniel", "Daniel", None, "Administrator", "Branch Sales Lead - Namasuba", "Sales", "MAIN", "MG-017"),
    ("alena", "Alena", None, "Administrator", "Showroom Sales Lead - Kabalagala", "Sales", "SHOW", "MG-018"),
]
# Who works at the showroom; everybody else works at Namasuba
SHOWROOM_STAFF = {"MG-003", "MG-016", "MG-018"}  # Brian Okello, Juliet Namatovu, Alena
# employee code -> line manager's employee code (HR org chart; Goals & Performance follows it)
SUPERVISORS = {"MG-002": "MG-001", "MG-006": "MG-001", "MG-008": "MG-001", "MG-009": "MG-001", "MG-010": "MG-001",
               "MG-005": "MG-006", "MG-007": "MG-006", "MG-011": "MG-010", "MG-012": "MG-010", "MG-013": "MG-010",
               "MG-014": "MG-009", "MG-015": "MG-009", "MG-017": "MG-002", "MG-018": "MG-002",
               "MG-004": "MG-017", "MG-003": "MG-018", "MG-016": "MG-018"}

# Open-market purchases (cash, no fixed supplier): code, name, customer?, supplier?, term, phone, email, company?
MARKET_SUPPLIER = ("S-MKT", "Market", False, True, "CASH", None, None, False)
MARKET_NOTE = "Open-market purchases paid in cash (small items bought at the market, no fixed supplier)."

# Stock the head office sends to the Kabalagala showroom (immediate transfer YARD -> SHOW)
KABALAGALA_TRANSFER = [
    ("GRN-RR", {"Slab Thickness": "30 mm"}, 5), ("GRN-VW", {"Slab Thickness": "30 mm"}, 4),
    ("GRN-GW", {"Slab Thickness": "30 mm"}, 4), ("GRN-SG", {"Slab Thickness": "30 mm"}, 4),
    ("PAV", {"Paver Thickness": "60 mm", "Paver Colour": "Grey"}, 60),
    ("PAV", {"Paver Thickness": "60 mm", "Paver Colour": "Red"}, 40),
    ("PAV", {"Paver Thickness": "80 mm", "Paver Colour": "Charcoal"}, 20),
    ("BLK-HOL", {"Block Size": "4 inch"}, 800), ("BLK-HOL", {"Block Size": "6 inch"}, 600),
]

# Branch sales: key, seller (NEW_STAFF local part: the invoice takes the seller's branch, and its stock comes from that
# branch's warehouse), day offset, customer, payment mode, lines, payments. Line and payment as in SALES. Kabalagala
# sells only what it held before the transfer on earlier days (granite 20 mm and skirting); the transfer is today.
BRANCH_SALES = [
    ("N01", "daniel", -18, "C-FIDEL", "credit", [("BLK-HOL", 800, None, {"Block Size": "4 inch"}),
                                                  ("BLK-HOL", 600, None, {"Block Size": "6 inch"}),
                                                  ("SND-WHT", 12, None, {})], [(-10, "bank", "1220", 1.0)]),
    ("N02", "daniel", -15, "C-WALKIN", "mobile_money", [("BLK-SOL", 150, None, {"Block Size": "6 inch"}),
                                                         ("SRV-TRN", 1, None, {"Delivery Zone": "Within 10 km"})],
     [(-15, "mobile_money", "MOMO-MTN", 1.0)]),
    ("N03", "daniel", -12, "C-ZERI", "credit", [("AGG-STONE", 40, None, {"Aggregate Size": "14-25 mm"}),
                                                 ("AGG-DUST", 25, None, {"Stone Dust Grade": "0-5 mm"}),
                                                 ("AGG-HARD", 60, None, {}),
                                                 ("SRV-TRN", 4, None, {"Delivery Zone": "25-50 km"})],
     [(-4, "bank", "1210", 0.5)]),
    ("N04", "daniel", -9, "C-CANAN", "credit", [("GRN-VW", {"pieces": 2, "length": 2.8, "width": 0.6}, None,
                                                  {"Slab Thickness": "30 mm"}),
                                                 ("GRN-GW", {"pieces": 3, "length": 2.4, "width": 0.6}, None,
                                                  {"Slab Thickness": "20 mm"}),
                                                 ("SRV-CUT", {"pieces": 1, "length": 9.0}, None, {"Slab Thickness": "30 mm"}),
                                                 ("SRV-MLD", {"pieces": 1, "length": 9.0}, None,
                                                  {"Molding Profile": "Full bullnose"})], [(-2, "bank", "1210", 1.0)]),
    ("N05", "daniel", -6, "C-PAUL", "cash", [("PAV", {"pieces": 1, "length": 7.0, "width": 5.0}, None,
                                               {"Paver Thickness": "60 mm", "Paver Colour": "Grey"}),
                                              ("BLK-HOL", 300, None, {"Block Size": "6 inch"})],
     [(-6, "cash", "1100", 1.0)]),
    ("N06", "daniel", -3, "C-KABS", "credit", [("BLK-HOL", 1200, None, {"Block Size": "8 inch"}),
                                                ("BLK-SOL", 400, None, {"Block Size": "8 inch"}),
                                                ("SND-WHT", 8, None, {}),
                                                ("SRV-TRN", 2, None, {"Delivery Zone": "10-25 km"})], []),
    ("N07", "daniel", -1, "C-FIDEL", "credit", [("AGG-DUST", 15, None, {"Stone Dust Grade": "0-8 mm"}),
                                                 ("SND-WHT", 10, None, {})], []),
    ("N08", "daniel", 0, "C-WALKIN", "mobile_money", [("PAV", {"pieces": 1, "length": 4.0, "width": 3.0}, None,
                                                       {"Paver Thickness": "80 mm", "Paver Colour": "Charcoal"}),
                                                      ("SRV-TRN", 1, None, {"Delivery Zone": "Within 10 km"})],
     [(0, "mobile_money", "MOMO-MTN", 1.0)]),
    ("K01", "alena", -17, "C-WALKIN", "mobile_money", [("GRN-RR", {"pieces": 1, "length": 2.4, "width": 0.6}, None,
                                                        {"Slab Thickness": "20 mm"}),
                                                       ("GRN-SKT", {"pieces": 3, "length": 2.4}, None,
                                                        {"Granite Colour": "Royal Red", "Skirting Height": "10 cm"})],
     [(-17, "mobile_money", "MOMO-MTN", 1.0)]),
    ("K02", "alena", -14, "C-KABS", "credit", [("GRN-SBB", {"pieces": 2, "length": 2.8, "width": 0.6}, None,
                                                 {"Slab Thickness": "20 mm"}),
                                                ("GRN-SKT", {"pieces": 4, "length": 2.4}, None,
                                                 {"Granite Colour": "Spotted Black with Brown",
                                                  "Skirting Height": "10 cm"})], [(-5, "bank", "1220", 1.0)]),
    ("K03", "alena", -11, "C-PAUL", "cash", [("GRN-DF", {"pieces": 1, "length": 3.0, "width": 0.6}, None,
                                               {"Slab Thickness": "20 mm"}),
                                              ("SRV-CUT", {"pieces": 1, "length": 3.0}, None, {"Slab Thickness": "20 mm"}),
                                              ("SRV-MLD", {"pieces": 1, "length": 3.0}, None,
                                               {"Molding Profile": "Half bullnose"})], [(-11, "cash", "1100", 1.0)]),
    ("K04", "alena", -8, "C-WALKIN", "mobile_money", [("GRN-SG", {"pieces": 1, "length": 2.4, "width": 0.6}, None,
                                                       {"Slab Thickness": "20 mm"}),
                                                      ("GRN-SKT", {"pieces": 2, "length": 2.4}, None,
                                                       {"Granite Colour": "Spotted Green", "Skirting Height": "10 cm"})],
     [(-8, "mobile_money", "MOMO-MTN", 1.0)]),
    ("K05", "alena", -5, "C-CANAN", "credit", [("GRN-VW", {"pieces": 2, "length": 2.4, "width": 0.6}, None,
                                                 {"Slab Thickness": "20 mm"}),
                                                ("SRV-MLD", {"pieces": 1, "length": 4.8}, None, {"Molding Profile": "Ogee"})],
     []),
    ("K06", "alena", -2, "C-WALKIN", "cash", [("GRN-SGB", {"pieces": 1, "length": 2.8, "width": 0.6}, None,
                                                {"Slab Thickness": "20 mm"}),
                                               ("SRV-CUT", {"pieces": 1, "length": 2.8}, None, {"Slab Thickness": "20 mm"})],
     [(-2, "cash", "1100", 1.0)]),
    ("K07", "alena", 0, "C-KABS", "credit", [("PAV", {"pieces": 1, "length": 5.0, "width": 4.0}, None,
                                               {"Paver Thickness": "60 mm", "Paver Colour": "Red"}),
                                              ("BLK-HOL", 300, None, {"Block Size": "4 inch"})],
     [(0, "bank", "1210", 0.5)]),
]
