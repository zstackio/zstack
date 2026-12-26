package org.zstack.header.core.external.plugin

import org.zstack.header.core.external.plugin.APICheckFeaturePluginDisableReply

doc {
    title "CheckFeaturePluginDisable"

    category "external.plugin"

    desc """查询停用功能插件前还有哪些对象在使用它们，不做任何变更，也不影响停用"""

    rest {
        request {
			url "GET /v1/feature-plugins/disable-check"

			header (Authorization: 'OAuth the-session-uuid')

            clz APICheckFeaturePluginDisableMsg.class

            desc """"""
            
			params {

				column {
					name "pluginIds"
					enclosedIn ""
					desc "功能插件ID"
					location "query"
					type "List"
					optional false
					since "5.7.0"
				}
				column {
					name "systemTags"
					enclosedIn ""
					desc "系统标签"
					location "query"
					type "List"
					optional true
					since "5.7.0"
				}
				column {
					name "userTags"
					enclosedIn ""
					desc "用户标签"
					location "query"
					type "List"
					optional true
					since "5.7.0"
				}
			}
        }

        response {
            clz APICheckFeaturePluginDisableReply.class
        }
    }
}