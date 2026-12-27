package com.tomato.config;

import java.io.IOException;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.core.StandardHost;
import org.apache.catalina.valves.ErrorReportValve;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;

/**
 * Some requests fail before a controller sees them: a URL with %00 in it, or an exception in a filter. Tomcat would
 * answer with an HTML page, but an API has one error format.
 */
public class JsonErrorValve extends ErrorReportValve {
    @Override
    protected void report(Request request, Response response, Throwable problem) {
        if (response.getStatus() < 400 || response.getContentWritten() > 0 || !response.setErrorReported()) return;
        HttpStatus status = HttpStatus.valueOf(response.getStatus());
        response.setContentType("application/json");
        try {
            response.getReporter().write("{\"error\":{\"code\":\"" + status.name() + "\",\"message\":\"" + status.getReasonPhrase() + "\"}}");
        } catch (IOException e) {
            // the client has gone
        }
    }

    @Configuration
    static class Use {
        @Bean
        WebServerFactoryCustomizer<TomcatServletWebServerFactory> jsonErrors() {
            return factory -> factory.addContextCustomizers(context ->
                    ((StandardHost) context.getParent()).setErrorReportValveClass(JsonErrorValve.class.getName()));
        }
    }
}
