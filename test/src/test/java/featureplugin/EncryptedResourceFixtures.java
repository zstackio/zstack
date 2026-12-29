package featureplugin;

import org.zstack.header.core.encrypt.EncryptColumn;
import org.zstack.header.vo.ResourceVO;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.Id;
import javax.persistence.Table;

/**
 * Entities with and without an encrypted column, for TestEncryptedResourceEntities.
 */
public class EncryptedResourceFixtures {
    @Entity
    @Table
    public static class SecretResourceVO extends ResourceVO {
        @Column
        @EncryptColumn
        private String password;
    }

    // as a feature plugin's entity: its own table, not a resource
    @Entity
    @Table
    public static class PluginCredentialVO {
        @Id
        @Column
        private String uuid;

        @Column
        @EncryptColumn
        private String password;
    }

    @Entity
    @Table
    public static class PlainPluginVO {
        @Id
        @Column
        private String uuid;

        @Column
        private String name;
    }
}
