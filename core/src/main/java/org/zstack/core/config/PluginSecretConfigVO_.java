package org.zstack.core.config;

import javax.persistence.metamodel.SingularAttribute;
import javax.persistence.metamodel.StaticMetamodel;
import java.sql.Timestamp;

@StaticMetamodel(PluginSecretConfigVO.class)
public class PluginSecretConfigVO_ {
    public static volatile SingularAttribute<PluginSecretConfigVO, String> uuid;
    public static volatile SingularAttribute<PluginSecretConfigVO, String> category;
    public static volatile SingularAttribute<PluginSecretConfigVO, String> name;
    public static volatile SingularAttribute<PluginSecretConfigVO, String> resourceUuid;
    public static volatile SingularAttribute<PluginSecretConfigVO, String> resourceKey;
    public static volatile SingularAttribute<PluginSecretConfigVO, String> resourceType;
    public static volatile SingularAttribute<PluginSecretConfigVO, String> value;
    public static volatile SingularAttribute<PluginSecretConfigVO, Timestamp> createDate;
    public static volatile SingularAttribute<PluginSecretConfigVO, Timestamp> lastOpDate;
}
