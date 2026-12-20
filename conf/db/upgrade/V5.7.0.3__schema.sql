-- the router plugin runtime's fill-in generation and the set sent at a revision, on databases that ran V5.7.0.2
CALL ADD_COLUMN('RouterPluginRevisionVO', 'fillInGeneration', 'BIGINT', 0, '0');
CALL ADD_COLUMN('RouterPluginRevisionVO', 'sent', 'MEDIUMTEXT', 1, NULL);
