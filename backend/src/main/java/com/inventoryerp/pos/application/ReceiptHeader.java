package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.PosSql.org;

import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.common.ReadMemo;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.settings.SettingsService;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** What stands at the head and the foot of a printed receipt: the settings {@code receipt.header} / {@code receipt.footer}. */
@Component
public class ReceiptHeader {

    static final String THANKS = "Thank you!";

    private final JdbcClient jdbc;
    private final SettingsService settings;

    public ReceiptHeader(JdbcClient jdbc, SettingsService settings) {
        this.jdbc = jdbc;
        this.settings = settings;
    }

    /** Org-level setting value; memoized for the request ({@link ReadMemo}) so one receipt render reads it once. */
    Object settingValue(String key) {
        return ReadMemo.get(() -> Optional.ofNullable(settings.getValue(key)), "setting", org(), key).orElse(null);
    }

    /**
     * The receipt header setting, with R-series fallbacks from the organisation (name, company address / phone / TIN)
     * for any field it leaves empty. Nest fell back to one cafe's name, address and phone number.
     */
    public Map<String, Object> header() {
        Map<String, Object> saved = PosSql.map(settingValue("receipt.header"));
        Map<String, Object> h = saved == null ? new LinkedHashMap<>() : new LinkedHashMap<>(saved);
        Map<String, Object> o = SqlRows.one(jdbc.sql("SELECT name, settings->>'address' AS address,"
                + " settings->>'phone' AS phone, COALESCE(NULLIF(settings->>'taxNumber', ''), settings->>'tin') AS tin"
                + " FROM \"Organization\" WHERE id = ?").param(org()));
        if (o != null) {
            fill(h, "businessName", o.get("name"));
            fill(h, "addressLine1", o.get("address"));
            fill(h, "phone", o.get("phone"));
            fill(h, "taxId", o.get("tin"));
        }
        return h;
    }

    public Map<String, Object> footer() {
        return PosSql.map(settingValue("receipt.footer"));
    }

    /**
     * What a till prints by itself while the server cannot be reached: the same head and foot as this server's receipts.
     * It is kept on the device with the till settings.
     */
    public Map<String, Object> forTill() {
        Map<String, Object> header = header();
        Map<String, Object> footer = footer();
        Object message = footer == null ? null : footer.get("message");
        return Obj.of("businessName", header.get("businessName"), "contact",
                PosReceiptsService.contactLines(header, "Tel: "), "taxId", header.get("taxId"),
                "footer", message == null ? THANKS : message);
    }

    private static void fill(Map<String, Object> h, String key, Object value) {
        Object cur = h.get(key);
        if ((cur == null || cur.toString().isBlank()) && value != null && !value.toString().isBlank()) {
            h.put(key, value.toString());
        }
    }
}
