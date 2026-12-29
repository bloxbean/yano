package org.yanoproject.api.model;

import org.yanoproject.api.EpochParamProvider;

import java.math.BigDecimal;
import java.math.BigInteger;

/** Dijkstra parameters 35–37. Preserve the rational price multiplier across epoch and replay boundaries. */
public record ReferenceScriptParams(long maxBytesPerTx, long stride, BigInteger numerator, BigInteger denominator) {
    public ReferenceScriptParams {
        if (maxBytesPerTx < 0 || maxBytesPerTx > 0xffff_ffffL || stride <= 0 || stride > 0xffff_ffffL
                || numerator.signum() <= 0 || denominator.signum() <= 0) {
            throw new IllegalArgumentException("Invalid Dijkstra reference script parameters");
        }
    }

    public static ReferenceScriptParams from(EpochParamProvider provider, int epoch) {
        if (provider.getProtocolMajor(epoch) != 12) return null;
        var limit = provider.getMaxRefScriptSizePerTx(epoch);
        var stride = provider.getRefScriptCostStride(epoch);
        var factor = provider.getRefScriptCostMultiplier(epoch);
        if (limit == null || stride == null || factor == null) return null;
        return new ReferenceScriptParams(limit, stride, factor.getNumerator(), factor.getDenominator());
    }

    public static ReferenceScriptParams decimal(long limit, long stride, BigDecimal multiplier) {
        var positiveScale = multiplier.scale() < 0 ? multiplier.setScale(0) : multiplier;
        return new ReferenceScriptParams(limit, stride, positiveScale.unscaledValue(),
                BigInteger.TEN.pow(positiveScale.scale()));
    }
}
