package io.github.warleysr.autopix.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;

public class DonorInfo {

    private final String donor;
    private final BigDecimal totalDecimal;
    private final int ordersCount;

    public DonorInfo(String donor, float total) {
        this(donor, total, 0);
    }

    public DonorInfo(String donor, float total, int ordersCount) {
        this(donor,
                Float.isFinite(total) ? new BigDecimal(Float.toString(total)) : BigDecimal.ZERO,
                ordersCount);
    }

    public DonorInfo(String donor, BigDecimal total) {
        this(donor, total, 0);
    }

    public DonorInfo(String donor, BigDecimal total, int ordersCount) {
        this.donor = donor;
        this.totalDecimal = (total != null ? total : BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        this.ordersCount = ordersCount;
    }

    public String getDonor() {
        return this.donor;
    }

    public float getTotal() {
        return this.totalDecimal.floatValue();
    }

    public BigDecimal getTotalDecimal() {
        return this.totalDecimal;
    }

    public int getOrdersCount() {
        return this.ordersCount;
    }
}
