package org.zstack.compute.vm;

import org.zstack.header.apimediator.ApiMessageInterceptionException;
import org.zstack.tag.EphemeralPatternSystemTag;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;
import org.zstack.header.tag.AdminOnlyTag;
import org.zstack.header.tag.TagDefinition;
import org.zstack.header.vm.VmInstanceVO;
import org.zstack.header.vm.VmNicVO;
import org.zstack.tag.PatternedSystemTag;
import org.zstack.tag.SensitiveTagOutputHandler;
import org.zstack.tag.SensitiveTag;
import org.zstack.tag.SystemTag;
import org.zstack.utils.YamlUtils;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.zstack.core.Platform.argerr;
import static org.zstack.utils.clouderrorcode.CloudOperationsErrorCode.ORG_ZSTACK_COMPUTE_VM_10377;

/**
 */
@TagDefinition
public class VmSystemTags {
    @AdminOnlyTag
    public static SystemTag VF_BOND_CLEANUP_REQUIRED = new SystemTag("vfBondCleanupRequired", VmNicVO.class);

    // Persistent dual-VF NIC identity, independent of guest configuration ownership.
    @AdminOnlyTag
    public static SystemTag USER_VM_VF_BOND = new SystemTag("userVmVfBond", VmNicVO.class);

    private static final String MIGRATION_TLS_PREFIX = "ephemeral::migrationTls";
    public static EphemeralPatternSystemTag MIGRATION_TLS = new EphemeralPatternSystemTag("migrationTls::{enabled}", VmInstanceVO.class);

    public static boolean requiresMigrationTls(List<String> tags) {
        Boolean selected = migrationTlsOverride(tags);
        return selected == null ? VmGlobalConfig.MIGRATION_TLS_ENABLED.value(Boolean.class) : selected;
    }

    public static Boolean migrationTlsOverride(List<String> tags) {
        Boolean selected = null;
        if (tags == null) {
            return null;
        }
        for (String tag : tags) {
            if (tag == null || !(tag.equals(MIGRATION_TLS_PREFIX) || tag.startsWith(MIGRATION_TLS_PREFIX + "::"))) {
                continue;
            }
            boolean enabled = tag.equals(MIGRATION_TLS_PREFIX + "::true");
            if ((!enabled && !tag.equals(MIGRATION_TLS_PREFIX + "::false")) || (selected != null && selected != enabled)) {
                throw new ApiMessageInterceptionException(argerr(ORG_ZSTACK_COMPUTE_VM_10377,
                        "migrationTls expects one value, true or false"));
            }
            selected = enabled;
        }
        return selected;
    }

    public static String HOSTNAME_TOKEN = "hostname";
    public static PatternedSystemTag HOSTNAME = new PatternedSystemTag(String.format("hostname::{%s}", HOSTNAME_TOKEN), VmInstanceVO.class);

    public static String SYNC_PORTS_TOKEN = "syncPorts";
    public static PatternedSystemTag SYNC_PORTS = new PatternedSystemTag(String.format("syncPorts::{%s}", SYNC_PORTS_TOKEN), VmInstanceVO.class);

    public static String SYNC_HOSTNAME_TOKEN = "syncHostname";
    public static PatternedSystemTag SYNC_HOSTNAME = new PatternedSystemTag(String.format("syncHostname::{%s}", SYNC_HOSTNAME_TOKEN), VmInstanceVO.class);

    public static String STATIC_IP_L3_UUID_TOKEN = "l3NetworkUuid";
    public static String STATIC_IP_TOKEN = "staticIp";
    public static PatternedSystemTag STATIC_IP = new PatternedSystemTag(String.format("staticIp::{%s}::{%s}", STATIC_IP_L3_UUID_TOKEN, STATIC_IP_TOKEN), VmInstanceVO.class);

    public static String IPV4_GATEWAY_L3_UUID_TOKEN = "l3NetworkUuid";
    public static String IPV4_GATEWAY_TOKEN = "ipv4Gateway";
    public static PatternedSystemTag IPV4_GATEWAY = new PatternedSystemTag(String.format("ipv4Gateway::{%s}::{%s}", IPV4_GATEWAY_L3_UUID_TOKEN, IPV4_GATEWAY_TOKEN), VmInstanceVO.class);

    public static String IPV6_GATEWAY_L3_UUID_TOKEN = "l3NetworkUuid";
    public static String IPV6_GATEWAY_TOKEN = "ipv6Gateway";
    public static PatternedSystemTag IPV6_GATEWAY = new PatternedSystemTag(String.format("ipv6Gateway::{%s}::{%s}", IPV6_GATEWAY_L3_UUID_TOKEN, IPV6_GATEWAY_TOKEN), VmInstanceVO.class);

    public static String IPV4_NETMASK_L3_UUID_TOKEN = "l3NetworkUuid";
    public static String IPV4_NETMASK_TOKEN = "ipv4Netmask";
    public static PatternedSystemTag IPV4_NETMASK = new PatternedSystemTag(String.format("ipv4Netmask::{%s}::{%s}", IPV4_NETMASK_L3_UUID_TOKEN, IPV4_NETMASK_TOKEN), VmInstanceVO.class);

    public static String IPV6_PREFIX_L3_UUID_TOKEN = "l3NetworkUuid";
    public static String IPV6_PREFIX_TOKEN = "ipv6Prefix";
    public static PatternedSystemTag IPV6_PREFIX = new PatternedSystemTag(String.format("ipv6Prefix::{%s}::{%s}", IPV6_PREFIX_L3_UUID_TOKEN, IPV6_PREFIX_TOKEN), VmInstanceVO.class);

    public static String MAC_TOKEN = "customMac";
    public static PatternedSystemTag CUSTOM_MAC = new PatternedSystemTag(String.format("customMac::{%s}::{%s}", STATIC_IP_L3_UUID_TOKEN, MAC_TOKEN), VmInstanceVO.class);

    public static String NIC_UUID_TOKEN = "customNicUuid";
    public static PatternedSystemTag CUSTOM_NIC_UUID = new PatternedSystemTag(String.format("customNicUuid::{%s}::{%s}", STATIC_IP_L3_UUID_TOKEN, NIC_UUID_TOKEN), VmInstanceVO.class);

    public static PatternedSystemTag WINDOWS_VOLUME_ON_VIRTIO = new PatternedSystemTag("windows::virtioVolume", VmInstanceVO.class);

    public static String USERDATA_TOKEN = "userdata";
    @SensitiveTag(tokens = {"userdata"}, customizeOutput = UserdataTagOutputHandler.class, supportsStorageEncryption = true)
    public static PatternedSystemTag USERDATA = new PatternedSystemTag(String.format("userdata::{%s}", USERDATA_TOKEN), VmInstanceVO.class);

    @Deprecated
    public static String SSHKEY_TOKEN = "sshkey";
    @Deprecated
    @SensitiveTag(tokens = {"sshkey"}, supportsStorageEncryption = true)
    public static PatternedSystemTag SSHKEY = new PatternedSystemTag(String.format("sshkey::{%s}", SSHKEY_TOKEN), VmInstanceVO.class);

    public static String ROOT_PASSWORD_TOKEN = "rootPassword";
    public static PatternedSystemTag ROOT_PASSWORD = new PatternedSystemTag(String.format("rootPassword::{%s}", ROOT_PASSWORD_TOKEN), VmInstanceVO.class);

    @Deprecated
    public static String ISO_DEVICEID_TOKEN = "deviceId";
    @Deprecated
    public static String ISO_TOKEN = "iso";
    @Deprecated
    public static PatternedSystemTag ISO = new PatternedSystemTag(String.format("iso::{%s}::{%s}", ISO_TOKEN, ISO_DEVICEID_TOKEN), VmInstanceVO.class);

    public static String BOOT_ORDER_TOKEN = "bootOrder";
    @AdminOnlyTag
    public static PatternedSystemTag BOOT_ORDER = new PatternedSystemTag(String.format("bootOrder::{%s}", BOOT_ORDER_TOKEN), VmInstanceVO.class);

    //this tag is deprecated.
    public static String CDROM_BOOT_ONCE_TOKEN = "cdromBootOnce";
    public static PatternedSystemTag CDROM_BOOT_ONCE = new PatternedSystemTag(String.format("cdromBootOnce::{%s}", CDROM_BOOT_ONCE_TOKEN), VmInstanceVO.class);

    public static String BOOT_ORDER_ONCE_TOKEN = "bootOrderOnce";
    public static PatternedSystemTag BOOT_ORDER_ONCE = new PatternedSystemTag(String.format("bootOrderOnce::{%s}", BOOT_ORDER_ONCE_TOKEN), VmInstanceVO.class);

    public static String CONSOLE_PASSWORD_TOKEN = "consolePassword";
    @SensitiveTag(tokens = {"consolePassword"}, supportsStorageEncryption = true)
    public static PatternedSystemTag CONSOLE_PASSWORD = new PatternedSystemTag(String.format("consolePassword::{%s}",CONSOLE_PASSWORD_TOKEN),VmInstanceVO.class);

    // set usbRedirect::true to enable usb redirect
    public static String USB_REDIRECT_TOKEN = "usbRedirect";
    public static PatternedSystemTag USB_REDIRECT = new PatternedSystemTag(String.format("usbRedirect::{%s}",USB_REDIRECT_TOKEN),VmInstanceVO.class);

    // set securityElementEnable::true to enable se redirect
    public static String SECURITY_ELEMENT_ENABLE_TOKEN = "securityElementEnable";
    public static PatternedSystemTag SECURITY_ELEMENT_ENABLE = new PatternedSystemTag(String.format("securityElementEnable::{%s}", SECURITY_ELEMENT_ENABLE_TOKEN),VmInstanceVO.class);

    // set hygonSecurityElementEnable::true to enable hygon se redirect
    public static String HYGON_SECURITY_ELEMENT_ENABLE_TOKEN = "hygonSecurityElementEnable";
    public static PatternedSystemTag HYGON_SECURITY_ELEMENT_ENABLE = new PatternedSystemTag(String.format("hygonSecurityElementEnable::{%s}", HYGON_SECURITY_ELEMENT_ENABLE_TOKEN),VmInstanceVO.class);

    // set rdpEnable::true to enable RDP tag
    public static String RDP_ENABLE_TOKEN = "RDPEnable";
    public static PatternedSystemTag RDP_ENABLE = new PatternedSystemTag(String.format("RDPEnable::{%s}",RDP_ENABLE_TOKEN),VmInstanceVO.class);

    // set VDIMonitorNumber::Integer to set how many monitor will be support for VDI
    public static String VDI_MONITOR_NUMBER_TOKEN = "VDIMonitorNumber";
    public static PatternedSystemTag VDI_MONITOR_NUMBER = new PatternedSystemTag(String.format("VDIMonitorNumber::{%s}",VDI_MONITOR_NUMBER_TOKEN),VmInstanceVO.class);

    public static String INSTANCEOFFERING_ONLINECHANGE_TOKEN = "instanceOfferingOnliechange";
    public static PatternedSystemTag INSTANCEOFFERING_ONLIECHANGE = new PatternedSystemTag(String.format("instanceOfferingOnlinechange::{%s}",INSTANCEOFFERING_ONLINECHANGE_TOKEN),VmInstanceVO.class);

    public static String PENDING_CAPACITY_CHNAGE_CPU_NUM_TOKEN = "cpuNum";
    public static String PENDING_CAPACITY_CHNAGE_CPU_SPEED_TOKEN = "cpuSpeed";
    public static String PENDING_CAPACITY_CHNAGE_MEMORY_TOKEN = "memory";
    public static PatternedSystemTag PENDING_CAPACITY_CHANGE = new PatternedSystemTag(
            String.format("pendingCapacityChange::cpuNum::{%s}::cpuSpeed::{%s}::memory::{%s}",  PENDING_CAPACITY_CHNAGE_CPU_NUM_TOKEN, PENDING_CAPACITY_CHNAGE_CPU_SPEED_TOKEN, PENDING_CAPACITY_CHNAGE_MEMORY_TOKEN),
            VmInstanceVO.class
    );
    public static String VM_INJECT_QEMUGA_TOKEN = "qemuga";
    public static PatternedSystemTag VM_INJECT_QEMUGA = new PatternedSystemTag(String.format("%s", VM_INJECT_QEMUGA_TOKEN), VmInstanceVO.class);

    public static String PRIMARY_STORAGE_UUID_FOR_DATA_VOLUME_TOKEN = "primaryStorageUuidForDataVolume";
    public static PatternedSystemTag PRIMARY_STORAGE_UUID_FOR_DATA_VOLUME = new PatternedSystemTag(String.format("primaryStorageUuidForDataVolume::{%s}", PRIMARY_STORAGE_UUID_FOR_DATA_VOLUME_TOKEN), VmInstanceVO.class);

    public static final String VM_SYSTEM_SERIAL_NUMBER_TOKEN = "vmSystemSerialNumber";
    public static PatternedSystemTag VM_SYSTEM_SERIAL_NUMBER = new PatternedSystemTag(String.format("vmSystemSerialNumber::{%s}", VM_SYSTEM_SERIAL_NUMBER_TOKEN), VmInstanceVO.class);

    public static String RELEASE_NIC_AFTER_DETACH_NIC_TOKEN = "releaseVmNicAfterDetachVmNic";
    public static PatternedSystemTag RELEASE_NIC_AFTER_DETACH_NIC = new PatternedSystemTag(String.format("releaseVmNicAfterDetachVmNic::{%s}", RELEASE_NIC_AFTER_DETACH_NIC_TOKEN), VmInstanceVO.class);

    public static String BOOT_MODE_TOKEN = "bootMode";
    public static PatternedSystemTag BOOT_MODE = new PatternedSystemTag(String.format("bootMode::{%s}", BOOT_MODE_TOKEN), VmInstanceVO.class);

    @AdminOnlyTag
    public static SystemTag LEGACY_OVMF = new SystemTag("vm::ovmf::legacy", VmInstanceVO.class);

    public static String BOOT_VOLUME_TOKEN = "bootVolume";
    public static PatternedSystemTag BOOT_VOLUME = new PatternedSystemTag(String.format("bootVolume::{%s}", BOOT_VOLUME_TOKEN), VmInstanceVO.class);

    public static String MAX_INSTANCE_PER_HOST_TOKEN = "maxInstancePerHost";
    public static PatternedSystemTag MAX_INSTANCE_PER_HOST = new PatternedSystemTag(String.format("maxInstancePerHost::{%s}", MAX_INSTANCE_PER_HOST_TOKEN), VmInstanceVO.class);

    public static PatternedSystemTag ADDITIONAL_QMP_ADDED = new PatternedSystemTag("additionalQmp", VmInstanceVO.class);

    public static String CLEAN_TRAFFIC_TOKEN = "cleanTraffic";
    public static PatternedSystemTag CLEAN_TRAFFIC = new PatternedSystemTag(String.format("cleanTraffic::{%s}", CLEAN_TRAFFIC_TOKEN), VmInstanceVO.class);

    public static String AUTO_SCALING_GROUP_UUID_TOKEN = "autoScalingGroupUuid";
    public static PatternedSystemTag AUTO_SCALING_GROUP_UUID = new PatternedSystemTag(String.format("autoScalingGroupUuid::{%s}", AUTO_SCALING_GROUP_UUID_TOKEN), VmInstanceVO.class);

    // only use by create vm
    public static String CD_ROM_LIST_TOKEN = "cdroms";
    public static String CD_ROM_0 = "cdrom0";
    public static String CD_ROM_1 = "cdrom1";
    public static String CD_ROM_2 = "cdrom2";
    public static PatternedSystemTag CREATE_VM_CD_ROM_LIST = new PatternedSystemTag(String.format("cdroms::{%s}::{%s}::{%s}", CD_ROM_0, CD_ROM_1, CD_ROM_2), VmInstanceVO.class);

    public static String CREATE_WITHOUT_CD_ROM_TOKEN = "createWithoutCdRom";
    public static PatternedSystemTag CREATE_WITHOUT_CD_ROM = new PatternedSystemTag(String.format("createWithoutCdRom::{%s}", CREATE_WITHOUT_CD_ROM_TOKEN), VmInstanceVO.class);

    public static String CD_ROM_UUID_TOKEN = "cdromUuid";
    public static PatternedSystemTag CD_ROM = new PatternedSystemTag(String.format("cdromUuid::{%s}", CD_ROM_UUID_TOKEN), VmInstanceVO.class);

    public static String VM_NIC_MULTIQUEUE_TOKEN = "nicMultiQueueNum";
    public static String VM_NIC_MULTIQUEUE_L3_TOKEN = "l3Uuid";
    public static PatternedSystemTag VM_NIC_MULTIQUEUE = new PatternedSystemTag(String.format("nicMultiQueueNum::{%s}::{%s}", VM_NIC_MULTIQUEUE_L3_TOKEN, VM_NIC_MULTIQUEUE_TOKEN), VmInstanceVO.class);

    @Deprecated
    public static final String V2V_VM_CDROMS_TOKEN = "v2vVmCdroms";
    public static PatternedSystemTag V2V_VM_CDROMS = new PatternedSystemTag(
            String.format("v2vVmCdroms::{%s}", V2V_VM_CDROMS_TOKEN),
            VmInstanceVO.class
    );

    public static final String MACHINE_TYPE_TOKEN = "vmMachineType";
    public static PatternedSystemTag MACHINE_TYPE = new PatternedSystemTag(
            String.format("vmMachineType::{%s}", MACHINE_TYPE_TOKEN),
            VmInstanceVO.class
    );

    public static PatternedSystemTag PACKER_BUILD = new PatternedSystemTag("packer", VmInstanceVO.class);
    public static final String VM_PRIORITY_TOKEN = "vmPriority";
    public static PatternedSystemTag VM_PRIORITY = new PatternedSystemTag(String.format("vmPriority::{%s}", VM_PRIORITY_TOKEN), VmInstanceVO.class);

    public static String SOUND_TYPE_TOKEN = "soundType";
    public static PatternedSystemTag SOUND_TYPE = new PatternedSystemTag(String.format("soundType::{%s}", SOUND_TYPE_TOKEN), VmInstanceVO.class);

    public static String QXL_RAM_TOKEN = "ram";
    public static String QXL_VRAM_TOKEN = "vram";
    public static String QXL_VGAMEM_TOKEN = "vgamem";
    public static PatternedSystemTag QXL_MEMORY = new PatternedSystemTag(String.format("qxlMemory::{%s}::{%s}::{%s}", QXL_RAM_TOKEN, QXL_VRAM_TOKEN, QXL_VGAMEM_TOKEN), VmInstanceVO.class);

    public static String MULTIPLE_GATEWAY_TOKEN = "vmMultipleGateway";
    public static PatternedSystemTag MULTIPLE_GATEWAY = new PatternedSystemTag(String.format("vmMultipleGateway::{%s}", MULTIPLE_GATEWAY_TOKEN), VmInstanceVO.class);

    public static String VM_GUEST_TOOLS_VERSION_TOKEN = "guestToolsVersion";
    public static PatternedSystemTag VM_GUEST_TOOLS =
            new PatternedSystemTag(String.format("GuestTools::{%s}", VM_GUEST_TOOLS_VERSION_TOKEN), VmInstanceVO.class);

    public static String VM_GUEST_TOOLS_PREVIEW_STATE_TOKEN = "guestToolsPreviewState";
    public static PatternedSystemTag VM_GUEST_TOOLS_PREVIEW_STATE =
            new PatternedSystemTag(String.format("GuestToolsPreviewState::{%s}", VM_GUEST_TOOLS_PREVIEW_STATE_TOKEN), VmInstanceVO.class);

    public static String VM_RESOURCE_BINGDING_TOKEN = "resourceUUids";
    public static PatternedSystemTag VM_RESOURCE_BINGDING =
            new PatternedSystemTag(String.format("resourceBindings::{%s}", VM_RESOURCE_BINGDING_TOKEN), VmInstanceVO.class);

    public static String RX_SIZE_TOKEN = "rxBufferSize";
    public static String TX_SIZE_TOKEN = "txBufferSize";
    public static PatternedSystemTag VM_VRING_BUFFER_SIZE = new PatternedSystemTag(String.format("vRingBufferSize::{%s}::{%s}", RX_SIZE_TOKEN, TX_SIZE_TOKEN), VmInstanceVO.class);

    public static SystemTag VIRTIO = new SystemTag("driver::virtio", VmInstanceVO.class);

    public static SystemTag NUMA = new SystemTag("numa", VmInstanceVO.class);

    public static String VM_IP_CHANGED_TOKEN = "ipChanged";
    public static PatternedSystemTag VM_IP_CHANGED =
            new PatternedSystemTag(String.format("ipChanged::{%s}", VM_IP_CHANGED_TOKEN), VmInstanceVO.class);

    public static String L3_UUID_TOKEN = "l3Uuid";
    public static String SECURITY_GROUP_UUIDS_TOKEN = "securityGroupUuids";
    public static PatternedSystemTag L3_NETWORK_SECURITY_GROUP_UUIDS_REF =
            new PatternedSystemTag(String.format("l3::{%s}::SecurityGroupUuids::{%s}", L3_UUID_TOKEN, SECURITY_GROUP_UUIDS_TOKEN),
                    VmInstanceVO.class);

    public static String SECURITY_GROUP_INGRESS_POLICY_TOKEN = "securityGroupIngressPolicy";
    public static String SECURITY_GROUP_EGRESS_POLICY_TOKEN = "securityGroupEgressPolicy";
    public static PatternedSystemTag SECURITY_GROUP_POLICY =
            new PatternedSystemTag(String.format("l3::{%s}::securityGroupIngressPolicy::{%s}::securityGroupEgressPolicy::{%s}",
                    L3_UUID_TOKEN, SECURITY_GROUP_INGRESS_POLICY_TOKEN, SECURITY_GROUP_EGRESS_POLICY_TOKEN),
                    VmInstanceVO.class);

    public static String DIRECTORY_UUID_TOKEN = "directoryUuid";
    public static PatternedSystemTag DIRECTORY_UUID = new PatternedSystemTag(String.format("directoryUuid::{%s}", DIRECTORY_UUID_TOKEN), VmInstanceVO.class);

    public static String USBDEVICE_UUID_TOKEN = "usbDeviceUuid";
    public static String usbDevice_attach_type_token = "attachType";
    public static PatternedSystemTag VM_ATTACH_USB = new PatternedSystemTag(String.format("usbDeviceUuid::{%s}::attachType::{%s}",
            USBDEVICE_UUID_TOKEN, usbDevice_attach_type_token), VmInstanceVO.class);
    public static final String XML_HOOK_TOKEN = "xmlHook";
    public static PatternedSystemTag XML_HOOK = new PatternedSystemTag(String.format("xmlHook::{%s}", XML_HOOK_TOKEN), VmInstanceVO.class);

    public static final String MARKET_PLACE_TOKEN = "marketplace::true";
    public static PatternedSystemTag CREATED_BY_MARKETPLACE = new PatternedSystemTag(
            MARKET_PLACE_TOKEN, VmInstanceVO.class
    );

    public static class UserdataTagOutputHandler implements SensitiveTagOutputHandler {
        private final String chpasswd = "chpasswd";
        private final String list = "list";

        @Override
        public String desensitizeTag(SystemTag systemTag, String tag) {
            if (!(systemTag instanceof PatternedSystemTag)) {
                return tag;
            }
            PatternedSystemTag patternedSystemTag = (PatternedSystemTag) systemTag;

            String[] sensitiveTokens = patternedSystemTag.annotation.tokens();
            if (sensitiveTokens == null || sensitiveTokens.length == 0) {
                return tag;
            }

            Map<String, String> tokens = org.zstack.utils.TagUtils.parseIfMatch(patternedSystemTag.getTagFormat(), tag);
            if (tokens == null || tokens.isEmpty()) {
                return tag;
            }

            for (String t : sensitiveTokens) {
                String base64Pattern = "^([A-Za-z0-9+/]{4})*([A-Za-z0-9+/]{4}|[A-Za-z0-9+/]{3}=|[A-Za-z0-9+/]{2}==)$";
                String userdata = tokens.get(t);
                if (PatternedSystemTag.hasCiphertextPrefix(userdata) || "*****".equals(userdata)) {
                    tokens.put(t, "*****");
                    return patternedSystemTag.instantiateTag(tokens);
                }
                if (Pattern.matches(base64Pattern, userdata)) {
                    userdata = new String(Base64.getDecoder().decode(userdata.getBytes()));
                }
                
                Object obj = YamlUtils.load(userdata);
                if (!(obj instanceof LinkedHashMap)) {
                    return tag;
                }
                LinkedHashMap<String, Object> userdataMap = (LinkedHashMap<String, Object>) obj;
                if (userdataMap.isEmpty()) {
                    return tag;
                }

                Object chpasswdValue = userdataMap.get(chpasswd);
                if (!(chpasswdValue instanceof LinkedHashMap)) {
                    return tag;
                }
                LinkedHashMap<String, Object> chpasswdMap = (LinkedHashMap<String, Object>) chpasswdValue;

                Object listValue = chpasswdMap.get(list);
                if (!(listValue instanceof String) || listValue.equals("")) {
                    return tag;
                }
                /*
                 * #cloud-config
                 * chpasswd:
                 *   list: |
                 *     root:password  ——>  *****:*****
                 *   expire: False
                 * */
                chpasswdMap.replace(list, "*****:*****\n");

                String maskedUserdata = YamlUtils.dump(userdataMap);
                maskedUserdata = "#cloud-config\n" + maskedUserdata;
                tokens.put(t, new String(Base64.getEncoder().encode(maskedUserdata.getBytes())));
            }
            return patternedSystemTag.instantiateTag(tokens);
        }
    }

    // DNS servers for VM NIC, format: staticDns::{l3NetworkUuid}::{dns1,dns2,dns3}
    public static String STATIC_DNS_L3_UUID_TOKEN = "l3NetworkUuid";
    public static String STATIC_DNS_TOKEN = "staticDns";
    public static PatternedSystemTag STATIC_DNS = new PatternedSystemTag(String.format("staticDns::{%s}::{%s}", STATIC_DNS_L3_UUID_TOKEN, STATIC_DNS_TOKEN), VmInstanceVO.class);

    public static PatternedSystemTag VM_STATE_PAUSED_AFTER_MIGRATE = new PatternedSystemTag(("vmPausedAfterMigrate"), VmInstanceVO.class);

    public static String HA_PRE_FENCE_SUSPECT_HOST_UUID_TOKEN = "suspectHostUuid";
    public static String HA_PRE_FENCE_ACCESSIBLE_PEER_HOST_UUID_TOKEN = "accessiblePeerHostUuid";
    public static PatternedSystemTag HA_PRE_FENCE_PENDING =
            new PatternedSystemTag(String.format("haPreFencePending::{%s}::{%s}",
                    HA_PRE_FENCE_SUSPECT_HOST_UUID_TOKEN,
                    HA_PRE_FENCE_ACCESSIBLE_PEER_HOST_UUID_TOKEN), VmInstanceVO.class);

    public static PatternedSystemTag VM_MEMORY_ACCESS_MODE_SHARED = new PatternedSystemTag(("vmMemoryAccessModeShared"), VmInstanceVO.class);

    public static String ZNS_NIC_MODE_TOKEN = "znsNicMode";
    public static PatternedSystemTag ZNS_NIC_MODE = new PatternedSystemTag(
            String.format("%s::{%s}", ZNS_NIC_MODE_TOKEN, ZNS_NIC_MODE_TOKEN), VmInstanceVO.class);

    public static String IFACE_ID_TOKEN = "ifaceId";
    public static PatternedSystemTag IFACE_ID = new PatternedSystemTag(
            String.format("ifaceId::{%s}", IFACE_ID_TOKEN), VmNicVO.class);
}
