-- a disabled plugin stays installed, with its data and settings, and runs on no management node
CALL ADD_COLUMN('FeaturePluginVO', 'state', 'VARCHAR(32)', 0, 'Enabled');
