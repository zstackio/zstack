package org.zstack.network.service.virtualrouter;


import org.zstack.header.configuration.PythonClass;
import org.zstack.header.network.service.NetworkServiceProviderType;

@PythonClass
public interface VirtualRouterConstant {
    @PythonClass
	public static final String VIRTUAL_ROUTER_PROVIDER_TYPE = "VirtualRouter";
    @PythonClass
	public static final String VIRTUAL_ROUTER_VM_TYPE = "VirtualRouter";
    @PythonClass
	public static final String VIRTUAL_ROUTER_OFFERING_TYPE = "VirtualRouter";

	public static final String ACTION_CATEGORY = "virtualRouter";

    public static final NetworkServiceProviderType PROVIDER_TYPE = new NetworkServiceProviderType(VIRTUAL_ROUTER_PROVIDER_TYPE);

	public static final String VR_RESULT_VM = "ResultVirtualRouterVm";
	public static final String VR_PORT_FORWARDING_RULE = "PortForwardingRule";

	public static final String SERVICE_ID = "virtualRouter";

	@org.zstack.header.rest.AllowLegacy

	public static final String VR_ECHO_PATH = "/echo";
	@org.zstack.header.rest.AllowLegacy
	public static final String VR_GET_TYPE_PATH = "/type";
	@org.zstack.header.rest.AllowLegacy
	public static final String VR_CONFIGURE_NIC_PATH = "/configurenic";
	@org.zstack.header.rest.AllowLegacy
	public static final String VR_REMOVE_NIC_PATH = "/removenic";
	@org.zstack.header.rest.AllowLegacy
	public static final String VR_CONFIGURE_NIC_FIREWALL_DEFAULT_ACTION_PATH = "/configurenicdefaultaction";
	@org.zstack.header.rest.AllowLegacy
	public static final String VR_ADD_DHCP_PATH = "/adddhcp";
	@org.zstack.header.rest.AllowLegacy
	public static final String VR_REMOVE_DHCP_PATH = "/removedhcp";
	@org.zstack.header.rest.AllowLegacy
	public static final String VR_REFRESH_DHCP_SERVER_PATH = "/refreshDhcpServer";
	@org.zstack.header.rest.AllowLegacy
	public static final String VR_START_DHCP_SERVER_PATH = "/startDhcpServer";
	@org.zstack.header.rest.AllowLegacy
	public static final String VR_STOP_DHCP_SERVER_PATH = "/stopDhcpServer";
	public static final String VR_SET_SNAT_PATH = "/setsnat";
    @org.zstack.header.rest.AllowLegacy
    public static final String VR_SYNC_SNAT_PATH = "/syncsnat";
	@org.zstack.header.rest.AllowLegacy
	public static final String VR_REMOVE_SNAT_PATH = "/removesnat";
	@org.zstack.header.rest.AllowLegacy
	public static final String VR_REMOVE_DNS_PATH = "/removedns";
	@org.zstack.header.rest.AllowLegacy
	public static final String VR_SET_DNS_PATH = "/setdns";
	@org.zstack.header.rest.AllowLegacy
	public static final String VR_CREATE_PORT_FORWARDING = "/createportforwarding";
	@org.zstack.header.rest.AllowLegacy
	public static final String VR_REVOKE_PORT_FORWARDING = "/revokeportforwarding";
	@org.zstack.header.rest.AllowLegacy
	public static final String VR_SYNC_PORT_FORWARDING = "/syncportforwarding";
    @org.zstack.header.rest.AllowLegacy
    public static final String VR_CREATE_EIP = "/createeip";
    @org.zstack.header.rest.AllowLegacy
    public static final String VR_REMOVE_EIP = "/removeeip";
    @org.zstack.header.rest.AllowLegacy
    public static final String VR_SYNC_EIP = "/synceip";
    @org.zstack.header.rest.AllowLegacy
    public static final String VR_INIT = "/init";
	@org.zstack.header.rest.AllowLegacy
	public static final String VR_PING = "/ping";
	@org.zstack.header.rest.AllowLegacy
	public static final String VR_CHANGE_DEFAULT_ROUTE_NETWORK = "/changeDefaultNic";

	@org.zstack.header.rest.AllowLegacy
	public static final String VR_CREATE_VIP = "/createvip";
	@org.zstack.header.rest.AllowLegacy
	public static final String VR_REMOVE_VIP = "/removevip";

	@org.zstack.header.rest.AllowLegacy
	public static final String VR_CONFIG_PROMTAIL = "/promtail/config";

	public static final String VR_KVM_CREATE_BOOTSTRAP_ISO_PATH = "/virtualrouter/createbootstrapiso";
	public static final String VR_KVM_DELETE_BOOTSTRAP_ISO_PATH = "/virtualrouter/deletebootstrapiso";

	public static final String VR_VIP = "VirtualRouterVip";
    public static final String VR_VIP_L3NETWORK = "VirtualRouterVipL3Network";

    public static final String ANSIBLE_PLAYBOOK_NAME = "virtualrouter.py";
    public static final String ANSIBLE_MODULE_PATH = "ansible/virtualrouter";
    public static final String SNAT_NETWORK_SERVICE_TYPE = "SNAT";
    public static final String IPSEC_NETWORK_SERVICE_TYPE = "IPsec";
    public static final String IPSEC_NETWORK_SERVICE_LATEST_VERSION = "5.9.4";
	public static final String IPSEC_NETWORK_SERVICE_EULER_2203 = "5.9.7";
    public static final String IPSEC_NETWORK_SERVICE_OLD_VERSION = "4.5.2";

	public static final String VR_CHANGE_DEFAULT_ROUTE_JOB = "changeDefaultNic";
	public static final String VR_DEFAULT_ROUTE_NETWORK = "defaultNetwork";

	public static final String VR_CONFIGURE_NTP = "/configurentp";

	public static final String TC_FOR_VIPQOS = "ConfigTcForVipQos";

	public static final String VR_KERNEL_VERSION = "5.4.80";
	public static final String VR_OLD_KERNEL_VERSION = "3.13.11";

	@org.zstack.header.rest.AllowLegacy
	public static final String VR_HA_MASTER_DEMOTE = "/keepalived/demote";

	public static enum Param {
        VR,
        VR_UUID,
        IS_NEW_CREATED,
        IS_RECONNECT,
        VIPS,
        PUB_VIP_UUID,
        VR_NIC,
		SERVICE_PROVIDER_TYPE,
		BACKEND,
		SNAT,
		IS_HA_ROUTER,
		APPLY_TO_VIRTUALROUTER,
    }

	public static final String X86_VPC_EULER_GUEST_OS_TYPE = "openEuler 22.03";
	public static final String X86_VPC_EULER_GUEST_OS_USER = "zstack";
	public static final String X86_VPC_VYOS_GUEST_OS_TYPE = "VyOS 1.1.7";
	public static final String X86_VPC_VYOS_GUEST_OS_USER = "vyos";
	public static final String ARM_VPC_VYOS_GUEST_OS_TYPE = "VyOS 1.2.0";
	public static final String ARM_VPC_VYOS_GUEST_OS_USER = "vyos";
}
