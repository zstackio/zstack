package org.zstack.header.core.external.plugin

import org.zstack.header.core.external.plugin.APIChangeFeaturePluginStateEvent

doc {
    title "ChangeFeaturePluginState"

    category "external.plugin"

    desc """停用或启用功能插件，所有管理节点不重启即生效。停用的插件不再运行，仍保持已安装，数据和配置保留；重启管理节点或升级平台后仍为停用"""

    rest {
        request {
			url "PUT /v1/feature-plugins/actions"

			header (Authorization: 'OAuth the-session-uuid')

            clz APIChangeFeaturePluginStateMsg.class

            desc """"""
            
			params {

				column {
					name "pluginIds"
					enclosedIn "changeFeaturePluginState"
					desc "功能插件ID列表"
					location "body"
					type "List"
					optional false
					since "5.7.0"
				}
				column {
					name "stateEvent"
					enclosedIn "changeFeaturePluginState"
					desc "启用或停用"
					location "body"
					type "String"
					optional false
					since "5.7.0"
					values ("enable","disable")
				}
				column {
					name "systemTags"
					enclosedIn ""
					desc "系统标签"
					location "body"
					type "List"
					optional true
					since "5.7.0"
				}
				column {
					name "userTags"
					enclosedIn ""
					desc "用户标签"
					location "body"
					type "List"
					optional true
					since "5.7.0"
				}
			}
        }

        response {
            clz APIChangeFeaturePluginStateEvent.class
        }
    }
}