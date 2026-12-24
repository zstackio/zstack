package org.zstack.header.core.external.plugin;

import org.zstack.header.other.APIAuditor;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.EnumType;
import javax.persistence.Enumerated;
import javax.persistence.Id;
import javax.persistence.Table;
import java.sql.Timestamp;

/**
 * The feature plugins every management node should have installed. zstack-ctl writes it,
 * and brings the plugin files of a management node to this state before the node starts.
 */
@Entity
@Table
public class FeaturePluginVO {
    @Id
    @Column
    private String id;
    @Column
    private String version;
    @Column
    private String sha256;
    @Column
    private String packageName;
    @Column
    private String descriptor;
    @Column
    @Enumerated(EnumType.STRING)
    private FeaturePluginState state = FeaturePluginState.Enabled;
    @Column
    private Timestamp createDate;
    @Column
    private Timestamp lastOpDate;

    /**
     * What the audit of an operation on a plugin names. AuditsVO.resourceUuid holds 32 characters, a plugin id up to
     * 48: a longer id is left out, as one that is not known (null); the record itself stays.
     */
    static APIAuditor.Result audited(String id) {
        return new APIAuditor.Result(id != null && id.length() <= 32 ? id : "", FeaturePluginVO.class);
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getVersion() {
        return version;
    }

    public void setVersion(String version) {
        this.version = version;
    }

    public String getSha256() {
        return sha256;
    }

    public void setSha256(String sha256) {
        this.sha256 = sha256;
    }

    public String getPackageName() {
        return packageName;
    }

    public void setPackageName(String packageName) {
        this.packageName = packageName;
    }

    public String getDescriptor() {
        return descriptor;
    }

    public void setDescriptor(String descriptor) {
        this.descriptor = descriptor;
    }

    public FeaturePluginState getState() {
        return state;
    }

    public void setState(FeaturePluginState state) {
        this.state = state;
    }

    public Timestamp getCreateDate() {
        return createDate;
    }

    public void setCreateDate(Timestamp createDate) {
        this.createDate = createDate;
    }

    public Timestamp getLastOpDate() {
        return lastOpDate;
    }

    public void setLastOpDate(Timestamp lastOpDate) {
        this.lastOpDate = lastOpDate;
    }
}
