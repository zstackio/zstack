/**
 * Tests and fixtures with classes the platform must not find. Its start scans every class below org.zstack and
 * registers the system tags, entities, inventories, resource settings, permissions and owned resources among them; a
 * defective one, as these tests need, would stop the start for every integration case. The scan does not reach here.
 */
package featureplugin;
