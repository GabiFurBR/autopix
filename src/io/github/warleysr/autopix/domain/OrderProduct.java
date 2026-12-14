package io.github.warleysr.autopix.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

import org.bukkit.inventory.ItemStack;

public class OrderProduct {

	private final String product;
	private final BigDecimal priceDecimal;
	private final ItemStack icon;
	private final List<String> preCommands;
	private final List<String> commands;

	public OrderProduct(String product, float price, ItemStack icon, List<String> preCommands, List<String> commands) {
		this(product,
				Float.isFinite(price)
						? new BigDecimal(Float.toString(price))
						: BigDecimal.ZERO,
				icon, preCommands, commands);
	}

	public OrderProduct(String product, BigDecimal price, ItemStack icon, List<String> preCommands, List<String> commands) {
		this.product = product;
		this.priceDecimal = (price != null ? price : BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
		this.icon = icon;
		this.preCommands = preCommands;
		this.commands = commands;
	}

	public String getProduct() {
		return this.product;
	}

	public float getPrice() {
		return this.priceDecimal.floatValue();
	}

	public BigDecimal getPriceDecimal() {
		return this.priceDecimal;
	}

	public ItemStack getIcon() {
		return this.icon;
	}

	public List<String> getPreCommands() {
		return this.preCommands;
	}

	public List<String> getCommands() {
		return this.commands;
	}

}
