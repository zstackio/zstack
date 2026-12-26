package org.zstack.header.core.external.plugin

import org.zstack.header.core.external.plugin.APIGetFeaturePluginHostsReply

doc {
    title "GetFeaturePluginHosts"

    category "external.plugin"

    desc """获取每台物理机上运行的功能插件版本和应有的版本。插件没有物理机部分或已停用时返回错误"""

    rest {
        request {
			url "GET /v1/feature-plugins/{pluginId}/hosts"

			header (Authorization: 'OAuth the-session-uuid')

            clz APIGetFeaturePluginHostsMsg.class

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
            clz APIGetFeaturePluginHostsReply.class
        }
    }
}