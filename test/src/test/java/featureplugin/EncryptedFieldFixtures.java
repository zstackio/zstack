package featureplugin;

import org.zstack.core.convert.PasswordConverter;
import org.zstack.core.convert.SpecialDataConverter;

import javax.persistence.Column;
import javax.persistence.Convert;
import javax.persistence.Entity;
import javax.persistence.Id;
import javax.persistence.MappedSuperclass;
import javax.persistence.Table;

/**
 * Entities with columns that the platform converts, for TestEncryptedPluginFields.
 */
public class EncryptedFieldFixtures {
    @Entity
    @Table
    public static class PlatformSecretVO {
        @Id
        @Column
        private String uuid;
        @Column
        @Convert(converter = PasswordConverter.class)
        private String password;
    }

    @Entity
    @Table
    public static class PluginSecretVO {
        @Id
        @Column
        private String uuid;
        @Column
        @Convert(converter = PasswordConverter.class)
        private String password;
        @Column
        @Convert(converter = SpecialDataConverter.class)
        private String token;
        @Column
        private String name;
    }

    @Entity
    @Table
    public static class PluginPlainVO {
        @Id
        @Column
        private String uuid;
        @Column
        private String password;
    }

    // the conversions find a column's rows by uuid
    @Entity
    @Table
    public static class PluginSecretWithoutUuidVO {
        @Id
        @Column
        private long id;
        @Column
        @Convert(converter = PasswordConverter.class)
        private String password;
    }

    // the conversions name an entity by its simple name, as JPQL entity and as table
    @Entity
    @Table(name = "PluginSecretTable")
    public static class PluginSecretWithTableNameVO {
        @Id
        @Column
        private String uuid;
        @Column
        @Convert(converter = PasswordConverter.class)
        private String password;
    }

    @Entity(name = "PluginSecretEntity")
    @Table
    public static class PluginSecretWithEntityNameVO {
        @Id
        @Column
        private String uuid;
        @Column
        @Convert(converter = PasswordConverter.class)
        private String password;
    }

    @MappedSuperclass
    public static class PluginSecretBase {
        @Column
        @Convert(converter = PasswordConverter.class)
        protected String inherited;
    }

    @Entity
    @Table
    public static class PluginSecretSubVO extends PluginSecretBase {
        @Id
        @Column
        private String uuid;
    }
}
