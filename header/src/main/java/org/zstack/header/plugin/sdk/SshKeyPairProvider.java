package org.zstack.header.plugin.sdk;

import org.zstack.header.errorcode.ErrorCode;

import java.util.List;

/** Contract 1.5. Only the platform-signed module adopting sshKeyPair can supply this bean.
 * Association returns null on success. Fetch returns public keys only. Calls have a 30 second bound. */
public interface SshKeyPairProvider {
    ErrorCode associateSshKeyPair(String vmUuid, List<String> keyPairUuids);
    List<String> fetchAssociatedSshKeyPairs(String vmUuid);
    void cloneSshKeyPairsToVm(String originVmUuid, String destVmUuid);
}
