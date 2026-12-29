package com.inventoryerp.pos.web;

import com.inventoryerp.kernel.idempotency.Idempotent;
import com.inventoryerp.kernel.idempotency.IdempotencyService;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.kernel.security.Throttle;
import com.inventoryerp.pos.application.PosOrdersService;
import com.inventoryerp.pos.application.PosService;
import com.inventoryerp.pos.application.PosSql;
import com.inventoryerp.pos.web.PosOrderDtos.AddOrderItemsRequest;
import com.inventoryerp.pos.web.PosOrderDtos.ApproveSaleRequest;
import com.inventoryerp.pos.web.PosOrderDtos.CancelOrderRequest;
import com.inventoryerp.pos.web.PosOrderDtos.CreateOrderRequest;
import com.inventoryerp.pos.web.PosOrderDtos.FireKitchenRequest;
import com.inventoryerp.pos.web.PosOrderDtos.GenerateInvoiceRequest;
import com.inventoryerp.pos.web.PosOrderDtos.MergeOrderRequest;
import com.inventoryerp.pos.web.PosOrderDtos.MoveTableRequest;
import com.inventoryerp.pos.web.PosOrderDtos.QuoteOrderRequest;
import com.inventoryerp.pos.web.PosOrderDtos.SaveOrderItemsRequest;
import com.inventoryerp.pos.web.PosOrderDtos.VoidOrderItemRequest;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/** {@code /pos/orders} (port of {@code PosOrdersController} in {@code order/pos-orders.controller.ts}). */
@RestController
@RequestMapping("/pos/orders")
public class PosOrdersController {

    private final PosOrdersService orders;
    private final PosService sales;
    private final IdempotencyService idempotency;
    private final JsonMapper mapper;

    public PosOrdersController(PosOrdersService orders, PosService sales, IdempotencyService idempotency,
            JsonMapper mapper) {
        this.mapper = mapper;
        this.orders = orders;
        this.sales = sales;
        this.idempotency = idempotency;
    }

    @GetMapping
    @RequirePermissions(Permissions.POS__READ)
    public List<Map<String, Object>> list(@RequestParam(required = false) String status,
            @RequestParam(required = false) String tableId, @RequestParam(required = false) String cashSessionId) {
        return orders.list(status, tableId, cashSessionId);
    }

    @GetMapping("/by-table/{tableId}")
    @RequirePermissions(Permissions.POS__READ)
    public Map<String, Object> byTable(@PathVariable String tableId) {
        return orders.getOpenOrderForTable(tableId);
    }

    @GetMapping("/open")
    @RequirePermissions(Permissions.POS__READ)
    public Map<String, Object> listOpen(@RequestParam(required = false) String orderType,
            @RequestParam(required = false) String cashSessionId, @RequestParam(required = false) String branchId,
            @RequestParam(required = false) String search) {
        return orders.listOpenOrders(orderType, cashSessionId, branchId, search);
    }

    @GetMapping("/{id}")
    @RequirePermissions(Permissions.POS__READ)
    public Map<String, Object> get(@PathVariable String id) {
        return orders.getOrder(id);
    }

    @GetMapping("/{id}/milestones")
    @RequirePermissions(Permissions.POS__READ)
    public List<Map<String, Object>> milestones(@PathVariable String id) {
        return orders.getMilestones(id);
    }

    @PostMapping("/quote")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.POS__CHECKOUT)
    public Map<String, Object> quote(@Valid @RequestBody QuoteOrderRequest dto) {
        return orders.quote(PosDtos.data(dto));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.POS__CHECKOUT)
    public Map<String, Object> create(@Valid @RequestBody CreateOrderRequest dto,
            @RequestHeader(value = "Idempotency-Key", required = false) String keyHeader) {
        String key = IdempotencyService.readKey(keyHeader);
        Map<String, Object> order;
        if (key == null) {
            order = orders.createOrder(PosDtos.data(dto));
        } else {
            // POS remediation W6: a create retried after its response was lost returns the first order instead of
            // opening a second one. The key stays optional and the status stays 201 (Android and older web builds send
            // none); @Idempotent is not used because it rewrites the status to 200.
            // #113 review: the key names the sale (the web sends its cart key), so a retry whose cart grew meanwhile
            // still gets the order already made — the client then saves the extra lines with PUT items. Only the
            // create itself runs under the key (one transaction): a refused or failed create committed nothing and
            // releases the key, and kitchen routing below can never leave a created order behind a pending record.
            Object body = idempotency.executeWithKey("pos-order-create:" + key, "pos-order-create", "POST",
                    "/pos/orders", null, () -> new IdempotencyService.Result(false, 201,
                            orders.createOrder(PosDtos.data(dto))), true).body();
            // a replay hands back the stored JSON: typed back to a map so OpenAPI keeps the response shape
            order = body instanceof Map<?, ?> m ? PosSql.map(m) : PosSql.map(mapper.convertValue(body, Map.class));
        }
        orders.autoSendRoutedLines((String) order.get("id")); // best effort, never throws; a replay sends nothing new
        return order;
    }

    @PutMapping("/{id}/items")
    @RequirePermissions(Permissions.POS__CHECKOUT)
    public Map<String, Object> saveItems(@PathVariable String id, @Valid @RequestBody SaveOrderItemsRequest dto) {
        return orders.saveItems(id, PosDtos.data(dto));
    }

    @PostMapping("/{id}/items")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.POS__CHECKOUT)
    public Map<String, Object> addItems(@PathVariable String id, @Valid @RequestBody AddOrderItemsRequest dto) {
        return orders.addItems(id, PosDtos.data(dto));
    }

    @DeleteMapping("/{id}/items/{itemId}")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.POS__VOID)
    public Map<String, Object> voidItem(@PathVariable String id, @PathVariable String itemId,
            @Valid @RequestBody VoidOrderItemRequest dto) {
        return orders.voidItem(id, itemId, PosDtos.data(dto));
    }

    @PostMapping("/{id}/fire-kitchen")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.POS__CHECKOUT)
    public Map<String, Object> fireKitchen(@PathVariable String id,
            @Valid @RequestBody(required = false) FireKitchenRequest body) {
        return orders.fireKitchen(id, body == null ? null : body.course(), false, null,
                body != null && Boolean.TRUE.equals(body.uncoursedOnly()));
    }

    @PostMapping("/{id}/move")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.TABLES__TRANSFER)
    public Map<String, Object> move(@PathVariable String id, @Valid @RequestBody MoveTableRequest dto) {
        return orders.moveTable(id, dto.targetTableId());
    }

    @PostMapping("/{id}/merge")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.TABLES__MERGE)
    public Map<String, Object> merge(@PathVariable String id, @Valid @RequestBody MergeOrderRequest dto) {
        return orders.mergeOrders(id, dto.sourceOrderId());
    }

    @PostMapping("/{id}/cancel")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.POS__CHECKOUT)
    public Map<String, Object> cancel(@PathVariable String id, @Valid @RequestBody CancelOrderRequest dto) {
        return orders.cancelOrder(id, dto.reason(), null, dto.overrideById(), dto.overridePin());
    }

    @PostMapping("/{id}/reopen")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.POS__OVERRIDE)
    public Map<String, Object> reopen(@PathVariable String id) {
        return orders.reopenOrder(id);
    }

    @PostMapping("/{id}/invoice")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.POS__CHECKOUT)
    public Map<String, Object> generateInvoice(@PathVariable String id, @Valid @RequestBody GenerateInvoiceRequest dto) {
        return sales.billOrder(id, PosDtos.data(dto));
    }

    /** ADR-S113: a manager approves a sale with a chosen price list; the approval stays with the parked sale. */
    @PostMapping("/{id}/approval")
    @ResponseStatus(HttpStatus.CREATED)
    @Throttle(limit = 10, ttlMs = 60_000)
    @RequirePermissions(Permissions.POS__CHECKOUT)
    public Map<String, Object> approve(@PathVariable String id, @Valid @RequestBody ApproveSaleRequest dto) {
        return sales.approveSale(id, PosDtos.data(dto));
    }
}
