package org.zstack.header.core.external.plugin

import org.zstack.header.core.external.plugin.APICheckFeaturePluginUninstallReply

doc {
    title "CheckFeaturePluginUninstall"

    category "external.plugin"

    desc """检查一个已安装的功能插件能否卸载，不做任何变更：返回拒绝卸载的原因，以及插件的卸载检查查到的数据"""

    rest {
        request {
			url "GET /v1/feature-plugins/{pluginId}/uninstall-check"

			header (Authorization: 'OAuth the-session-uuid')

            clz APICheckFeaturePluginUninstallMsg.class

            desc """"""
            
			params {

				column {
					name "pluginId"
					enclosedIn ""
					desc "功能插件ID"
					location "url"
					type "String"
					optional false
					since "5.5.48"
				}
				column {
					name "systemTags"
					enclosedIn ""
					desc "系统标签"
					location "query"
					type "List"
					optional true
					since "5.5.48"
				}
				column {
					name "userTags"
					enclosedIn ""
					desc "用户标签"
					location "query"
					type "List"
					optional true
					since "5.5.48"
				}
			}
        }

        response {
            clz APICheckFeaturePluginUninstallReply.class
        }
    }
}