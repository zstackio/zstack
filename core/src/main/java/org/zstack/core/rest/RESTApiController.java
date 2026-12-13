package org.zstack.core.rest;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import org.apache.commons.lang.StringUtils;
import org.apache.http.HttpStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.zstack.core.errorcode.GlobalErrorCodeI18nService;
import org.zstack.core.errorcode.LocaleUtils;
import org.zstack.core.log.LogSafeGson;
import org.zstack.header.message.APIMessage;
import org.zstack.header.message.APISyncCallMessage;
import org.zstack.header.message.APIEvent;
import org.zstack.header.message.Message;
import org.zstack.header.message.MessageReply;
import org.zstack.header.rest.RESTApiFacade;
import org.zstack.header.rest.RESTConstant;
import org.zstack.header.rest.RESTFacade;
import org.zstack.header.rest.RestAPIResponse;
import org.zstack.header.rest.RestException;
import org.zstack.utils.HttpServletRequestUtils;
import org.zstack.utils.Utils;
import org.zstack.utils.gson.JSONObjectUtil;
import org.zstack.utils.logging.CLogger;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.Collections;

@Controller
public class RESTApiController {
    private static final CLogger logger = Utils.getLogger(RESTApiController.class);
    @Autowired
    private RESTApiFacade restApi;
    @Autowired
    private RESTFacade restf;
    @Autowired
    private GlobalErrorCodeI18nService i18nService;

    @RequestMapping(value = RESTConstant.REST_API_RESULT + "{uuid}", method = {RequestMethod.GET, RequestMethod.PUT})
    public void queryResult(@PathVariable String uuid, HttpServletRequest req, HttpServletResponse rsp) throws IOException {
        try {
            String auth = req.getHeader("Authorization");
            String sessionUuid = StringUtils.startsWithIgnoreCase(auth, "OAuth ")
                    ? auth.substring("OAuth ".length()).trim() : null;
            RestAPIResponse apiRsp = restApi.getResult(uuid, sessionUuid);
            if (apiRsp == null) {
                rsp.sendError(HttpStatus.SC_NOT_FOUND, String.format("No api result[uuid:%s] found", uuid));
                return;
            }
            String locale = resolveLocale(req);
            localizeRestAPIResponse(apiRsp, locale, hasAcceptLanguage(req));
            rsp.setCharacterEncoding("UTF-8");
            PrintWriter writer = rsp.getWriter();
            String res = JSONObjectUtil.toJsonString(apiRsp);
            rsp.setStatus(HttpStatus.SC_OK);
            writer.write(res);
        } catch (RestException e) {
            rsp.sendError(e.statusCode, e.error);
        } catch (Throwable t) {
            logger.warn(t.getMessage(), t);
            rsp.sendError(HttpStatus.SC_INTERNAL_SERVER_ERROR, t.getMessage());
        }
    }

    private String handleByMessageType(String body, String clientIp, String clientBrowser, String locale,
                                       boolean localizeDetails) {
        APIMessage amsg = null;
        try {
            amsg = (APIMessage) RESTApiDecoder.loads(body);
            amsg.setClientIp(clientIp);
            amsg.setClientBrowser(clientBrowser);
        } catch (Throwable t) {
            return t.getMessage();
        }

        RestAPIResponse rsp = null;
        if (amsg instanceof APISyncCallMessage) {
            rsp = restApi.call(amsg);
        } else {
            rsp = restApi.send(amsg);
        }
        localizeRestAPIResponse(rsp, locale, localizeDetails);
        return JSONObjectUtil.toJsonString(rsp);
    }

    @RequestMapping(value = RESTConstant.REST_API_CALL, method = {RequestMethod.POST, RequestMethod.PUT})
    public void post(HttpServletRequest request, HttpServletResponse response) throws IOException {
        HttpEntity<String> entity = restf.httpServletRequestToHttpEntity(request);
        String clientIp = HttpServletRequestUtils.getClientIP(request);
        String clientBrowser = HttpServletRequestUtils.getClientBrowser(request);
        String locale = resolveLocale(request);
        try {
            String ret = handleByMessageType(entity.getBody(), clientIp, clientBrowser, locale,
                    hasAcceptLanguage(request));
            response.setStatus(HttpStatus.SC_OK);
            response.setCharacterEncoding("UTF-8");
            PrintWriter writer = response.getWriter();
            writer.write(ret);
        } catch (Throwable t) {
            StringBuilder sb = new StringBuilder(String.format("Error when calling %s", request.getRequestURI()));
            sb.append(String.format("\nheaders: %s", entity.getHeaders().toString()));
            sb.append(String.format("\nbody: %s", loggedBody(entity.getBody())));
            sb.append(String.format("\nexception message: %s", t.getMessage()));
            logger.debug(sb.toString(), t);
            response.sendError(HttpStatus.SC_INTERNAL_SERVER_ERROR, sb.toString());
        }
    }

    /**
     * The body of a call to this controller as its error line and answer show it: for the message class it names
     * ({"<class>": {...}}), through the message maskers already registered for that class, so a secret setting's value
     * shows as the mark; the very text given when nothing is masked, no class is named or it is not JSON.
     */
    public static String loggedBody(String body) {
        try {
            JsonElement e = JsonParser.parseString(body);
            if (!e.isJsonObject() || e.getAsJsonObject().size() != 1) {
                return body;
            }
            String name = e.getAsJsonObject().keySet().iterator().next();
            // the class is not initialized here; an unknown name leaves the body as given
            Class<?> clz = Class.forName(name, false, RESTApiController.class.getClassLoader());
            return LogSafeGson.maskRequestBody(clz, name, Collections.emptyMap(), body);
        } catch (Throwable t) {
            return body;
        }
    }

    private String resolveLocale(HttpServletRequest req) {
        String acceptLanguage = req.getHeader("Accept-Language");
        return LocaleUtils.resolveLocale(acceptLanguage, i18nService.getAvailableLocales());
    }

    private boolean hasAcceptLanguage(HttpServletRequest req) {
        String acceptLanguage = req.getHeader("Accept-Language");
        return acceptLanguage != null && !acceptLanguage.trim().isEmpty();
    }

    private void localizeRestAPIResponse(RestAPIResponse rsp, String locale, boolean localizeDetails) {
        if (rsp == null || rsp.getResult() == null || locale == null) {
            return;
        }

        try {
            Message msg = RESTApiDecoder.loads(rsp.getResult());
            if (msg instanceof MessageReply) {
                MessageReply reply = (MessageReply) msg;
                if (!reply.isSuccess() && reply.getError() != null) {
                    if (localizeDetails) {
                        reply.setError(i18nService.localizeErrorCodeDetails(reply.getError(), locale));
                    } else {
                        i18nService.localizeErrorCode(reply.getError(), locale);
                    }
                    rsp.setResult(RESTApiDecoder.dump(reply));
                }
            } else if (msg instanceof APIEvent) {
                APIEvent evt = (APIEvent) msg;
                if (!evt.isSuccess() && evt.getError() != null) {
                    if (localizeDetails) {
                        evt.setError(i18nService.localizeErrorCodeDetails(evt.getError(), locale));
                    } else {
                        i18nService.localizeErrorCode(evt.getError(), locale);
                    }
                    rsp.setResult(RESTApiDecoder.dump(evt));
                }
            }
        } catch (Exception e) {
            logger.debug(String.format("failed to localize RestAPIResponse: %s", e.getMessage()), e);
        }
    }

}
