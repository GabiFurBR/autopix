package io.github.warleysr.autopix.inventory;

import java.math.BigDecimal;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;

import io.github.warleysr.autopix.domain.OrderProduct;

public class AutoPixInventoryHolder implements InventoryHolder {

    public enum MenuType {
        SHOP,
        CART,
        CONFIRM,
        HISTORY
    }

    private final MenuType menuType;
    private final String menuName;
    private final String ownerName;
    private Inventory inventory;
    private final Map<Integer, String> cartEntries = new ConcurrentHashMap<>();
    private final Map<Integer, Integer> historyOrderIds = new ConcurrentHashMap<>();

    private volatile String confirmMenu;
    private volatile int confirmSlot = -1;
    private volatile OrderProduct confirmProduct;
    private volatile BigDecimal confirmFinalPrice;
    private volatile String confirmCoupon;
    private volatile int confirmDiscountPercent;

    public AutoPixInventoryHolder(MenuType menuType, String menuName, String ownerName) {
        this.menuType = menuType;
        this.menuName = menuName;
        this.ownerName = ownerName;
    }

    public MenuType getMenuType() {
        return menuType;
    }

    public String getMenuName() {
        return menuName;
    }

    public String getOwnerName() {
        return ownerName;
    }

    public void setCartEntry(int slot, String key) {
        if (key != null) cartEntries.put(slot, key);
    }

    public String getCartEntry(int slot) {
        return cartEntries.get(slot);
    }

    public void setHistoryOrderId(int slot, int orderId) {
        historyOrderIds.put(slot, orderId);
    }

    public Integer getHistoryOrderId(int slot) {
        return historyOrderIds.get(slot);
    }

    public void clearHistoryOrderIds() {
        historyOrderIds.clear();
    }

    public void setConfirmationSnapshot(String confirmMenu, int confirmSlot, OrderProduct confirmProduct,
                                        BigDecimal confirmFinalPrice, String confirmCoupon,
                                        int confirmDiscountPercent) {
        this.confirmMenu = confirmMenu;
        this.confirmSlot = confirmSlot;
        this.confirmProduct = confirmProduct;
        this.confirmFinalPrice = confirmFinalPrice;
        this.confirmCoupon = confirmCoupon;
        this.confirmDiscountPercent = confirmDiscountPercent;
    }

    public String getConfirmMenu() {
        return confirmMenu;
    }

    public int getConfirmSlot() {
        return confirmSlot;
    }

    public OrderProduct getConfirmProduct() {
        return confirmProduct;
    }

    public BigDecimal getConfirmFinalPrice() {
        return confirmFinalPrice;
    }

    public String getConfirmCoupon() {
        return confirmCoupon;
    }

    public int getConfirmDiscountPercent() {
        return confirmDiscountPercent;
    }

    public void setInventory(Inventory inventory) {
        this.inventory = inventory;
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }
}
