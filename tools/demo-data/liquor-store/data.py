"""Master data for the Liquor Store demo company (fictional business and people, illustrative UGX shelf prices).

Products are real brands with their real EAN barcodes, so a scanner works at the till; photos come from Open Food
Facts (see fetch_images.py and images/CREDITS.md). Shelf prices include VAT 18 % (retail practice); costs are
illustrative.
"""

COMPANY = {
    "code": "LIQUOR", "name": "Bottle & Barrel Liquor Store", "timezone": "Africa/Kampala", "currency": "UGX",
    "address": "Plot 7, Bukoto Street, Kamwokya, Kampala, Uganda", "phone": "+256 700 000 707",
    "email": "shop@liquorstore.test", "tin": "1000000707",
}
DOMAIN = "liquorstore.test"

# email local part, first, last, role, job title, POS PIN (None = no till login)
STAFF = [
    ("admin", "Daniel", "Ssempijja", "Administrator", "Owner / General Manager", None),
    ("manager", "Patricia", "Namuli", "Store Manager", "Store Manager", "2468"),
    ("cashier1", "Ivan", "Kiggundu", "Cashier", "Cashier - Till 1", "1357"),
    ("cashier2", "Brenda", "Achieng", "Cashier", "Cashier - Till 2", "9753"),
    ("stock", "Ronald", "Tumusiime", "Storekeeper", "Stock Controller", None),
    ("finance", "Harriet", "Nansubuga", "Finance Manager", "Accountant", None),
]

CASHIER_PERMS = [
    "pos:read", "pos:checkout", "pos:hold", "pos:discount", "pos:void", "pos:credit",
    "cash_session:open", "cash_session:read", "cash_session:close",
    "branch:read", "partner:read", "partners.view", "product:read", "products.view", "product_category:read",
    "uom:read", "tax:read", "user:read", "cash_register:read", "account:read"]

CUSTOM_ROLES = {
    "Cashier": ("Sells at the till: scans, holds, takes payment, opens and closes the shift", CASHIER_PERMS),
    "Store Manager": ("Runs the shop floor: till overrides and refunds, POS reports, stock counts and receiving",
                      CASHIER_PERMS + [
        "pos:reports", "pos:override", "pos:refund", "pos:price_override", "pos:delete_item",
        "cash_session:approve_variance", "cash_session:cash_out", "cash_session:reconcile",
        "inventory:read", "inventory:move", "inventory_location:read",
        "inventory_doc:create", "inventory_doc:read", "inventory_doc:approve", "inventory_count:read",
        "inventory_count:count", "inventory_count:submit", "goods_receipt:create", "goods_receipt:read",
        "goods_receipt:post", "product:create", "product:update"]),
    "Storekeeper": ("Receives, counts and moves stock in the back store", [
        "product:read", "products.view", "uom:read", "partner:read", "inventory:read", "inventory:move",
        "inventory_location:read", "inventory_doc:create", "inventory_doc:read", "inventory_doc:update",
        "inventory_count:read", "inventory_count:count", "inventory_count:submit", "goods_receipt:create",
        "goods_receipt:read", "goods_receipt:post"]),
}
FINANCE_MANAGER_EXTRA = ["inventory_valuation:read", "inventory_valuation:post", "opening_balance:read",
                         "opening_balance:post"]

BRANCH = ("KAM", "Kamwokya Shop")
# code, name, type. SHOP is the till location (both registers sell from it); STORE is the back store.
LOCATIONS = [("SHOP", "Shop Floor", "warehouse"), ("STORE", "Back Store", "warehouse")]

# GL accounts added to the bootstrap chart: code, name, category key, parent code
ACCOUNTS = [
    ("1210", "Stanbic Bank - Current Account", "bank", "1000"),
    ("1240", "Card Settlement (Visa/Mastercard)", "bank", "1000"),
    ("3010", "Owner's Capital", "equity", "3000"),
    ("4110", "Spirits Sales", "revenue", "4000"),
    ("4120", "Wine & Champagne Sales", "revenue", "4000"),
    ("4130", "Beer & Cider Sales", "revenue", "4000"),
    ("4140", "Soft Drinks & Snacks Sales", "revenue", "4000"),
    ("6110", "Electricity & Water", "operating_expense", "5000"),
    ("6120", "Shop Rent", "operating_expense", "5000"),
    ("6150", "Security", "operating_expense", "5000"),
]
BANKS = [("1210", "Stanbic Current", "Stanbic Bank Uganda", "9030012345678")]
# Tills selling from the Shop Floor; each register gets its own drawer account DRW-<code> when created
REGISTERS = [("TILL1", "Till 1 - Front Counter"), ("TILL2", "Till 2 - Express")]
OPENING_CASH = {"DRW-TILL1": 300_000, "DRW-TILL2": 200_000, "1210": 25_000_000, "MOMO-MTN": 1_500_000}
# Till tenders: code, label, kind, account code (None = the register's cash drawer), needs a reference
PAYMENT_METHODS = [("CASH", "Cash", "cash", None, False),
                   ("MTN", "MTN Mobile Money", "mobile_money", "MOMO-MTN", True),
                   ("AIRTEL", "Airtel Money", "mobile_money", "MOMO-AIRTEL", True),
                   ("CARD", "Card (Visa / Mastercard)", "card", "1240", True)]

# category -> income account
CATEGORIES = {
    "Whisky": "4110", "Vodka": "4110", "Gin": "4110", "Rum": "4110", "Brandy & Cognac": "4110",
    "Liqueurs & Tequila": "4110", "Wine": "4120", "Champagne & Sparkling": "4120", "Beer": "4130",
    "Cider & Ready-to-Drink": "4130", "Soft Drinks & Mixers": "4140", "Snacks": "4140",
}

# code, name, category, barcode, shelf price (VAT incl.), unit cost, opening qty (shop, back store), pack, description
# pack = (unit code, bottles per pack, pack price) or None. Image = images/<code>.jpg.
P = [
    # Whisky
    ("WH-JWB", "Johnnie Walker Black Label 12 Yrs 700 ml", "Whisky", "5000267024202", 165000, 128000, (12, 24),
     ("CASE6", 6, 960000), "Blended Scotch whisky, aged 12 years. 40% ABV."),
    ("WH-JAM", "Jameson Irish Whiskey 700 ml", "Whisky", "5011007003005", 110000, 84000, (12, 36),
     ("CASE6", 6, 640000), "Triple-distilled blended Irish whiskey. 40% ABV."),
    ("WH-JD7", "Jack Daniel's Old No. 7 700 ml", "Whisky", "5099873089798", 150000, 116000, (10, 24), None,
     "Tennessee whiskey, charcoal mellowed. 40% ABV."),
    ("WH-GRT", "Grant's Triple Wood 700 ml", "Whisky", "5010327250007", 75000, 56000, (15, 36), None,
     "Blended Scotch whisky matured in three cask types. 40% ABV."),
    ("WH-CHV", "Chivas Regal 12 Yrs 700 ml", "Whisky", "5000299212837", 210000, 165000, (6, 12), None,
     "Premium blended Scotch whisky, aged 12 years. 40% ABV."),
    ("WH-GLF", "Glenfiddich 12 Yrs Single Malt 700 ml", "Whisky", "5010327000176", 280000, 220000, (4, 8), None,
     "Speyside single malt Scotch whisky. 40% ABV."),
    ("WH-BAL", "Ballantine's Finest 700 ml", "Whisky", "5010106113127", 75000, 56000, (12, 24), None,
     "Smooth blended Scotch whisky. 40% ABV."),
    # Vodka
    ("VO-SMR", "Smirnoff No. 21 Red Vodka 700 ml", "Vodka", "9310495084067", 55000, 40000, (20, 48),
     ("CASE12", 12, 630000), "Triple-distilled, ten-times filtered vodka. 37.5% ABV."),
    ("VO-GGS", "Grey Goose Vodka 700 ml", "Vodka", "5010677850100", 250000, 195000, (4, 6), None,
     "French premium vodka from Picardie wheat. 40% ABV."),
    # Gin
    ("GN-GRD", "Gordon's London Dry Gin 700 ml", "Gin", "5000289020602", 65000, 48000, (15, 36), None,
     "Classic juniper-led London dry gin. 37.5% ABV."),
    ("GN-GLB", "Gilbey's Special Dry Gin 750 ml", "Gin", "5010103261579", 45000, 33000, (20, 48),
     ("CASE12", 12, 515000), "London dry gin, a bar favourite. 37.5% ABV."),
    ("GN-BMB", "Bombay Sapphire London Dry Gin 700 ml", "Gin", "5010677714006", 120000, 92000, (8, 12), None,
     "Vapour-infused with ten botanicals. 40% ABV."),
    ("GN-TNQ", "Tanqueray London Dry Gin 700 ml", "Gin", "5000281015248", 115000, 88000, (6, 12), None,
     "Four-times distilled London dry gin. 43.1% ABV."),
    ("GN-UWG", "Red Waragi Gin 250 ml", "Gin", "6166000108505", 9000, 6200, (40, 96), ("CASE24", 24, 204000),
     "East African gin, pocket size. 40% ABV."),
    # Rum
    ("RM-CPM", "Captain Morgan Original Spiced Gold 700 ml", "Rum", "5000299223055", 75000, 56000, (10, 24), None,
     "Caribbean spiced rum. 35% ABV."),
    ("RM-BCD", "Bacardi Carta Blanca 700 ml", "Rum", "5010677012638", 70000, 52000, (10, 24), None,
     "Light, dry white rum for mixing. 37.5% ABV."),
    ("RM-MLB", "Malibu Coconut Rum 700 ml", "Rum", "5010284100018", 70000, 52000, (8, 18), None,
     "Caribbean white rum with coconut flavour. 21% ABV."),
    # Brandy & Cognac
    ("CG-HEN", "Hennessy V.S Cognac 1 L", "Brandy & Cognac", "3245990255307", 260000, 205000, (4, 8), None,
     "Cognac, aged in French oak. 40% ABV."),
    ("CG-MRT", "Martell V.S.O.P Cognac 700 ml", "Brandy & Cognac", "3219820005899", 260000, 204000, (4, 8), None,
     "Fine cognac aged in red-berry casks, gift box. 40% ABV."),
    # Liqueurs & Tequila
    ("LQ-BAI", "Baileys Original Irish Cream 750 ml", "Liqueurs & Tequila", "5011013100132", 85000, 64000, (10, 24),
     None, "Irish cream liqueur. 17% ABV."),
    ("LQ-AMR", "Amarula Cream Liqueur 750 ml", "Liqueurs & Tequila", "6001495062508", 75000, 56000, (10, 24), None,
     "Marula fruit cream liqueur from South Africa. 17% ABV."),
    ("LQ-JAG", "Jägermeister 1 L", "Liqueurs & Tequila", "4067700013002", 110000, 84000, (6, 12), None,
     "German herbal liqueur, 56 botanicals. 35% ABV."),
    ("LQ-JCE", "Jose Cuervo Especial Gold Tequila 700 ml", "Liqueurs & Tequila", "7501035042131", 110000, 84000,
     (6, 12), None, "Gold tequila. 38% ABV."),
    # Wine
    ("WN-RSR", "Robertson Semi-Sweet Red 3 L Box", "Wine", "6002039008204", 95000, 72000, (6, 12), None,
     "South African semi-sweet red wine in a bag-in-box."),
    ("WN-NDP", "Nederburg Pinotage 750 ml", "Wine", "6001108098344", 55000, 40000, (12, 24), ("CASE6", 6, 310000),
     "South African red: plum, cherry and spice."),
    ("WN-NDR", "Nederburg Rosé 750 ml", "Wine", "6001108098368", 50000, 36000, (8, 18), None,
     "South African rosé, fresh and fruity."),
    ("WN-YTS", "Yellow Tail Shiraz 750 ml", "Wine", "9322214006229", 60000, 44000, (10, 24), ("CASE6", 6, 340000),
     "Australian red: ripe berries, soft tannins."),
    ("WN-CDC", "Casillero del Diablo Cabernet Sauvignon 750 ml", "Wine", "7804320303178", 65000, 48000, (10, 18),
     None, "Chilean reserva cabernet sauvignon."),
    # Champagne & Sparkling
    ("SP-MOE", "Moët & Chandon Brut Impérial 750 ml", "Champagne & Sparkling", "3185370001233", 320000, 250000,
     (4, 8), None, "Champagne, brut. Celebrations and gifts."),
    ("SP-MAS", "Martini Asti Sparkling 750 ml", "Champagne & Sparkling", "8000570435402", 70000, 52000, (8, 18),
     None, "Sweet Italian sparkling wine. 7.5% ABV."),
    # Beer
    ("BR-TUS", "Tusker Lager 500 ml", "Beer", "6009603340128", 5000, 3500, (96, 240), ("CRATE25", 25, 115000),
     "East African lager. 4.2% ABV."),
    ("BR-HEI", "Heineken Lager 500 ml Can", "Beer", "8712000900045", 7000, 5000, (72, 192), ("CARTON24", 24, 158000),
     "Premium Dutch lager. 5% ABV."),
    ("BR-GFE", "Guinness Foreign Extra Stout 325 ml", "Beer", "5000213012017", 5500, 3900, (72, 192),
     ("CARTON24", 24, 124000), "Rich, bold stout. 7.5% ABV."),
    ("BR-CSL", "Castle Lite 330 ml", "Beer", "6003326015721", 5500, 3900, (48, 144), ("CARTON24", 24, 124000),
     "Extra cold lagered premium beer. 4% ABV."),
    ("BR-COR", "Corona Extra 355 ml", "Beer", "75032814", 8000, 5800, (48, 120), ("CARTON24", 24, 180000),
     "Mexican lager, serve with lime. 4.5% ABV."),
    ("BR-DSP", "Desperados Tequila Beer 330 ml", "Beer", "3119783007483", 7500, 5400, (24, 72), None,
     "Lager flavoured with tequila. 5.9% ABV."),
    # Cider & Ready-to-Drink
    ("CD-SAV", "Savanna Dry Premium Cider 330 ml", "Cider & Ready-to-Drink", "6001108028044", 7000, 5000, (48, 120),
     ("CARTON24", 24, 158000), "Dry apple cider. 6% ABV."),
    ("CD-HUN", "Hunter's Dry Cider 330 ml", "Cider & Ready-to-Drink", "6001108055187", 6500, 4600, (48, 120),
     ("CARTON24", 24, 146000), "Crisp dry cider. 4.5% ABV."),
    ("CD-SMI", "Smirnoff Ice 275 ml", "Cider & Ready-to-Drink", "5410316983693", 6000, 4200, (48, 96), None,
     "Vodka mixed drink with a citrus twist. 4% ABV."),
    # Soft drinks & mixers
    ("SD-COK", "Coca-Cola 330 ml Can", "Soft Drinks & Mixers", "5449000000996", 2500, 1600, (96, 240),
     ("CARTON24", 24, 55000), "Original taste."),
    ("SD-FAN", "Fanta Orange 500 ml", "Soft Drinks & Mixers", "5000112644869", 2500, 1600, (48, 144), None,
     "Orange soft drink."),
    ("SD-SPR", "Sprite 500 ml", "Soft Drinks & Mixers", "5000112658149", 2500, 1600, (48, 144), None,
     "Lemon-lime soft drink."),
    ("SD-TON", "Schweppes Indian Tonic Water 330 ml", "Soft Drinks & Mixers", "3124480186850", 3000, 1900, (48, 144),
     None, "The classic gin mixer."),
    ("SD-STN", "Stoney Ginger Beer 440 ml", "Soft Drinks & Mixers", "5449000664808", 3000, 1900, (48, 120), None,
     "Strong ginger soft drink."),
    ("SD-RBL", "Red Bull Energy Drink 250 ml", "Soft Drinks & Mixers", "90162602", 7000, 5000, (48, 120),
     ("CARTON24", 24, 160000), "Energy drink."),
    # Snacks
    ("SN-PRG", "Pringles Original 165 g", "Snacks", "5053990127726", 12000, 8500, (24, 48), None,
     "Stackable potato crisps."),
    ("SN-LAY", "Lay's Salted Crisps 60 g", "Snacks", "5900259109071", 4000, 2700, (36, 96), None,
     "Classic salted potato crisps."),
]

# Products sold in several bottle sizes (variant picker at the till): code, name, category, base description,
# [(size, barcode, price, cost, opening qty (shop, store))]. Image = images/<code>.jpg.
SIZED = [
    ("WH-JWR", "Johnnie Walker Red Label", "Whisky", "Blended Scotch whisky. 40% ABV.", [
        ("375 ml", "5000267014609", 45000, 34000, (12, 24)),
        ("750 ml", "5000267014005", 85000, 65000, (18, 48)),
        ("1 L", "5000267099026", 110000, 84000, (8, 24))]),
    ("VO-ABS", "Absolut Vodka", "Vodka", "Swedish vodka from winter wheat. 40% ABV.", [
        ("350 ml", "7312040017355", 45000, 34000, (12, 24)),
        ("700 ml", "7312040017683", 85000, 65000, (15, 36)),
        ("1 L", "7312040017034", 110000, 84000, (6, 18))]),
]

# Photo taken from another Open Food Facts entry of the same product (a clearer front shot): code -> barcode
IMAGE_FROM = {"SP-MOE": "3185370000021", "RM-BCD": "5010677012850", "LQ-AMR": "6001495062577",
              "CD-HUN": "6001108001481"}

# Pack units (count category, bigger than a bottle): code, name, symbol
PACK_UNITS = [("CASE6", "Case of 6", "case6"), ("CASE12", "Case of 12", "case12"), ("CASE24", "Case of 24", "case24"),
              ("CARTON24", "Carton of 24", "ctn24"), ("CRATE25", "Crate of 25", "crate25")]

# code, name, customer, supplier, phone, email, company
PARTNERS = [
    ("C-WALKIN", "Walk-in Customer", True, False, None, None, False),
    ("C-KOLOLO", "Kololo Lounge & Grill", True, False, "+256 700 000 711", "orders@kololo-lounge.test", True),
    ("C-EVENTS", "Pearl Events & Catering", True, False, "+256 700 000 712", "bookings@pearlevents.test", True),
    ("C-OKELLO", "James Okello", True, False, "+256 772 000 713", None, False),
    ("C-NAKATO", "Grace Nakato", True, False, "+256 752 000 714", None, False),
    ("S-UBL", "Lakeside Breweries Distributors", False, True, "+256 700 000 721", "sales@lakeside-dist.test", True),
    ("S-SPIRITS", "Capital Spirits Wholesale", False, True, "+256 700 000 722", "trade@capitalspirits.test", True),
    ("S-WINES", "Cape Vineyards Importers", False, True, "+256 700 000 723", "orders@capevineyards.test", True),
    ("S-SODA", "Kampala Soft Drinks Depot", False, True, "+256 700 000 724", "depot@ksd.test", True),
]
OPENING_AR = {"C-KOLOLO": 1_850_000, "C-EVENTS": 3_200_000}
OPENING_AP = {"S-SPIRITS": 6_400_000, "S-UBL": 2_750_000}

EXPENSE_CATEGORIES = [("6110", "Electricity & Water"), ("6120", "Shop Rent"), ("6150", "Security")]
