package com.poscafe.pos.data.repo

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/**
 * Pack (case) barcodes in the unit the line is sold in.
 *
 * A `ProductPackaging.quantity` counts BASE units (Carton = 24 bottles). The POS sells a product line in its sales
 * unit (`Product.salesUomId`, the unit `salesPrice` is per), and the server reads a line's `quantity` in that unit. So
 * a scanned case must go on the cart as `pack.quantity ÷ factor` sales units, where `factor` is base units per one
 * sales unit (`UomConversionService.factorToBase`: the product's own `ProductUom.factor`, from the `uomConversions`
 * pull scope).
 *
 * Decimal maths only (the server's `DECIMAL_JS` context, 20 significant digits, half-up), rounded to the 6 decimal
 * places quantities are stored with (`Decimal(20, 6)`), so no float drift reaches the payload.
 */
object PackUnits {

    private val JS = MathContext(20, RoundingMode.HALF_UP)

    /** Quantity scale of every server quantity column. */
    const val QTY_SCALE = 6

    /**
     * Base units of one pack, as a decimal. The pack quantity is held as a double in Room; `BigDecimal.valueOf`
     * takes its shortest decimal form, which is the server's JSON text for any value with ≤ 15 significant digits.
     */
    fun packBaseQuantity(quantity: Double): BigDecimal = BigDecimal.valueOf(quantity)

    /**
     * The sales-unit quantity of a pack of [packBaseQty] base units, or null when it cannot be known exactly:
     * the product sells in a unit other than its base unit and the device holds no factor for it.
     *
     * @param baseUomId the product's base (stock) unit, `Product.uomId` (null = none: the server converts with 1)
     * @param salesUomId the product's sales unit, `Product.salesUomId` (null = sold in the base unit)
     * @param salesFactor base units per one sales unit (`ProductUom.factor` of the sales unit), when synced
     */
    fun salesQuantity(packBaseQty: BigDecimal, baseUomId: String?, salesUomId: String?, salesFactor: BigDecimal?): BigDecimal? {
        // Same order as the server's factorToBase: no unit, no base unit or the base unit itself → 1.
        val factor = when {
            salesUomId == null || baseUomId == null || salesUomId == baseUomId -> BigDecimal.ONE
            salesFactor != null && salesFactor.signum() > 0 -> salesFactor
            else -> return null
        }
        return normalize(packBaseQty.divide(factor, JS))
    }

    /** [salesQuantity] for a factor synced as decimal text (null or unparsable = unknown). */
    fun salesQuantity(packBaseQty: BigDecimal, baseUomId: String?, salesUomId: String?, salesFactorText: String?): BigDecimal? =
        salesQuantity(packBaseQty, baseUomId, salesUomId, salesFactorText?.trim()?.toBigDecimalOrNull())

    /** Rounded to [QTY_SCALE] places, trailing zeros dropped (24.000000 → 24). */
    fun normalize(q: BigDecimal): BigDecimal {
        val r = q.setScale(QTY_SCALE, RoundingMode.HALF_UP).stripTrailingZeros()
        return if (r.scale() < 0) r.setScale(0) else r
    }

    /** Why a pack scan was refused when [salesQuantity] is null. */
    fun unknownFactorMessage(productName: String, packName: String): String =
        "$productName · $packName: this till does not know how many sales units the pack holds — sync, or sell it by unit"
}
