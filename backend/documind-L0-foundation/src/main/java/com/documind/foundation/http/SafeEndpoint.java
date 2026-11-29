package com.documind.foundation.http;

import java.net.URI;
import java.util.Locale;

/** Display only an allowed protocol, host and port; strip user info, paths and query strings. */
public final class SafeEndpoint {
    private SafeEndpoint() { }
    public static String origin(String value) {
        if(value==null || value.isBlank()) return null;
        try {
            String text=value.strip();if(text.startsWith("jdbc:")) text=text.substring(5);
            var uri=URI.create(text);String scheme=uri.getScheme();
            if(scheme==null || uri.getHost()==null || uri.getPort()>65535) return null;
            scheme=scheme.toLowerCase(Locale.ROOT);
            if(!java.util.Set.of("http","https","postgresql","redis","rediss","tcp").contains(scheme)) return null;
            return new URI(scheme,null,uri.getHost(),uri.getPort(),null,null,null).toASCIIString();
        } catch(Exception invalid) {return null;}
    }
}
