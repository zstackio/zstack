package org.zstack.header.rest;

import org.springframework.web.util.UriComponentsBuilder;

/** Identifies Agent requests and carries their addresses through the REST send paths. */
public final class AgentRequest {
    private final String url;
    private final String secureUrl;

    public AgentRequest(String url) {
        this(url, url);
    }

    public AgentRequest(String url, String secureUrl) {
        this.secureUrl = secureUrl;
        this.url = url;
    }

    public static AgentRequest fromHttpUrl(String url) {
        return new AgentRequest(url,
                UriComponentsBuilder.fromHttpUrl(url).scheme("https").build().toUriString());
    }

    public String getUrl() { return url; }
    public String getSecureUrl() { return secureUrl; }

    @Override
    public String toString() { return url; }
}
