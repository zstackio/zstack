package org.zstack.core.config;

import org.zstack.core.convert.PasswordConverter;
import org.zstack.header.core.encrypt.EncryptColumn;
import org.zstack.header.vo.ForeignKey;
import org.zstack.header.vo.ResourceVO;

import javax.persistence.*;
import java.sql.Timestamp;

/**
 * The value of a feature plugin's setting declared secret, kept apart from the platform's own setting rows
 * (GlobalConfigVO, ResourceConfigVO), whose row of a secret setting holds only the mark. A global secret setting's
 * value has resourceUuid NULL; a per-resource one's has the resource's uuid. resourceKey, never NULL, is the resource's
 * uuid or the empty string for the global value: the unique key (category, name, resourceKey) allows one row per
 * setting and resource, the global one included, which a NULL resourceUuid in the key would not bind. The value column is converted by the
 * platform's PasswordConverter, so it is encrypted when the platform encrypts stored passwords and kept in clear
 * otherwise, exactly as the platform's own secrets are. A platform entity the start scan finds, keyed by uuid, so its
 * column is converted with the platform's own.
 */
@Entity
@Table(uniqueConstraints = @UniqueConstraint(columnNames = {"category", "name", "resourceKey"}))
public class PluginSecretConfigVO {
    @Id
    @Column
    private String uuid;

    @Column
    private String category;

    @Column(updatable = false)
    private String name;

    @Column
    @ForeignKey(parentEntityClass = ResourceVO.class, parentKey = "uuid", onDeleteAction = ForeignKey.ReferenceOption.CASCADE)
    private String resourceUuid;

    @Column(updatable = false)
    private String resourceKey;

    @Column
    private String resourceType;

    @Column
    @EncryptColumn
    @Convert(converter = PasswordConverter.class)
    private String value;

    @Column
    private Timestamp createDate;

    @Column
    private Timestamp lastOpDate;

    @PrePersist
    private void prePersist() {
        resourceKey = resourceUuid == null ? "" : resourceUuid;
    }

    @PreUpdate
    private void preUpdate() {
        lastOpDate = null;
    }

    public String getUuid() {
        return uuid;
    }

    public void setUuid(String uuid) {
        this.uuid = uuid;
    }

    public String getCategory() {
        return category;
    }

    public void setCategory(String category) {
        this.category = category;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getResourceUuid() {
        return resourceUuid;
    }

    public void setResourceUuid(String resourceUuid) {
        this.resourceUuid = resourceUuid;
    }

    public String getResourceType() {
        return resourceType;
    }

    public void setResourceType(String resourceType) {
        this.resourceType = resourceType;
    }

    public String getValue() {
        return value;
    }

    public void setValue(String value) {
        this.value = value;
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
