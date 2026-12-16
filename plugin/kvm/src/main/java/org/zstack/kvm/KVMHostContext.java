package org.zstack.kvm;


import org.zstack.header.rest.AgentRequest;
import org.springframework.web.util.UriComponentsBuilder;

public class KVMHostContext {
    private KVMHostInventory inventory;
    private String baseUrl;

    public KVMHostInventory getInventory() {
        return inventory;
    }
    public void setInventory(KVMHostInventory inventory) {
        this.inventory = inventory;
    }
    public String getBaseUrl() {
        return baseUrl;
    }
    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public AgentRequest buildUrl(String...path) {
        UriComponentsBuilder ub = UriComponentsBuilder.fromHttpUrl(baseUrl);
        for (String p : path) {
            ub.path(p);
        }
        String legacyUrl = ub.scheme("http").build().toString();
        return org.zstack.core.Platform.getComponentLoader().getComponent(org.zstack.header.rest.RESTFacade.class)
                .agentUrl(legacyUrl);
    }
}
