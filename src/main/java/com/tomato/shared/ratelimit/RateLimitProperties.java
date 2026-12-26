package com.tomato.shared.ratelimit;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "rate-limit")
public class RateLimitProperties {
    private boolean enabled = true;
    private long windowSeconds = 60;
    private int defaultRequests = 600;
    private int loginRequests = 10;
    private int supportRequests = 20;
    private int evalRequests = 30;
    private int trustedProxyHops = 1;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public long getWindowSeconds() { return windowSeconds; }
    public void setWindowSeconds(long value) { this.windowSeconds = value; }
    public int getDefaultRequests() { return defaultRequests; }
    public void setDefaultRequests(int value) { this.defaultRequests = value; }
    public int getLoginRequests() { return loginRequests; }
    public void setLoginRequests(int value) { this.loginRequests = value; }
    public int getSupportRequests() { return supportRequests; }
    public void setSupportRequests(int value) { this.supportRequests = value; }
    public int getEvalRequests() { return evalRequests; }
    public void setEvalRequests(int value) { this.evalRequests = value; }
    public int getTrustedProxyHops() { return trustedProxyHops; }
    public void setTrustedProxyHops(int value) { this.trustedProxyHops = value; }
}
