package com.poscafe.pos

import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.local.PosDatabase
import com.poscafe.pos.data.repo.AuthRepository
import com.poscafe.pos.data.repo.BarcodeLookup
import com.poscafe.pos.data.repo.BlindClose
import com.poscafe.pos.data.repo.CashSessionRepository
import com.poscafe.pos.data.repo.CatalogRepository
import com.poscafe.pos.data.repo.CustomerRepository
import com.poscafe.pos.data.repo.KitchenVoidRepository
import com.poscafe.pos.data.repo.MasterDataSync
import com.poscafe.pos.data.repo.ProductRepository
import com.poscafe.pos.data.repo.SaleRepository
import com.poscafe.pos.data.repo.TabRepository
import com.poscafe.pos.data.repo.TillPricing
import com.poscafe.pos.printing.ReceiptPrinter
import com.poscafe.pos.ui.screens.TerminalViewModel

/** The till's view model on a test database, wired as Hilt does it. */
internal fun tillViewModel(db: PosDatabase, config: DeviceConfig, auth: AuthRepository, printer: ReceiptPrinter): TerminalViewModel {
    val sync = MasterDataSync(db.opQueueDao(), config, auth)
    return TerminalViewModel(
        db.menuDao(), db.tableDao(), db.registerDao(), db.settingsDao(), db.productDao(), db.productCategoryDao(),
        db.productPackagingDao(), db.productVariantDao(),
        KitchenVoidRepository(db.opQueueDao(), db.cashSessionDao(), db.inventoryDao(), config),
        db.holdDao(), db.customerDao(), CustomerRepository(db.customerDao(), db.opQueueDao(), config), db.staffDao(),
        db.opQueueDao(), auth,
        SaleRepository(
            db.saleDao(), db.opQueueDao(), db.inventoryDao(), config, db, db.settingsDao(), db.menuDao(),
            db.cashSessionDao(),
        ),
        TabRepository(db.tabDao()),
        CashSessionRepository(
            db.cashSessionDao(), db.saleDao(), db.refundDao(), db.opQueueDao(), db.registerDao(),
            db.cashInventoryDao(), db.tabDao(), config, db.settingsDao(), db,
        ),
        printer,
        BarcodeLookup(db.productDao(), db.productVariantDao(), db.productPackagingDao(), db.productUomDao()),
        ProductRepository(db.productDao(), db.productCategoryDao(), sync),
        CatalogRepository(db.menuDao(), db.tableDao(), sync),
        config, db.cashInventoryDao(), BlindClose(db.settingsDao(), db.cashSessionDao(), auth),
        TillPricing(
            db.priceListDao(), db.customerCreditDao(), db.productDao(), db.productVariantDao(), db.productUomDao(),
            db.opQueueDao(), db.settingsDao(), config,
        ),
    )
}
