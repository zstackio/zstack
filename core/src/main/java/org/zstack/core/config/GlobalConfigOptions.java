package org.zstack.core.config;

import java.util.List;

public class GlobalConfigOptions {
    private List<String> validValue;
    private Long numberGreaterThan;
    private Long numberLessThan;
    private Long numberGreaterThanOrEqual;
    private Long numberLessThanOrEqual;
    // true only for a setting a plugin declared secret and for one of the platform named password, secret or token; null
    // (absent) for every other setting. The page reads it to show "set / not set" and a password input instead of the
    // stored value.
    private Boolean secret;

    public List<String> getValidValue() {
        return validValue;
    }

    public void setValidValue(List<String> validValue) {
        this.validValue = validValue;
    }

    public Long getNumberGreaterThan() {
        return numberGreaterThan;
    }

    public void setNumberGreaterThan(Long numberGreaterThan) {
        this.numberGreaterThan = numberGreaterThan;
    }

    public Long getNumberLessThan() {
        return numberLessThan;
    }

    public void setNumberLessThan(Long numberLessThan) {
        this.numberLessThan = numberLessThan;
    }

    public Long getNumberGreaterThanOrEqual() {
        return numberGreaterThanOrEqual;
    }

    public void setNumberGreaterThanOrEqual(Long numberGreaterThanOrEqual) {
        this.numberGreaterThanOrEqual = numberGreaterThanOrEqual;
    }

    public Long getNumberLessThanOrEqual() {
        return numberLessThanOrEqual;
    }

    public void setNumberLessThanOrEqual(Long numberLessThanOrEqual) {
        this.numberLessThanOrEqual = numberLessThanOrEqual;
    }

    public Boolean getSecret() {
        return secret;
    }

    public void setSecret(Boolean secret) {
        this.secret = secret;
    }
}
