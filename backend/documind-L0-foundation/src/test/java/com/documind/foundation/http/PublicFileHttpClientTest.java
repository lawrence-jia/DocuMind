package com.documind.foundation.http;
import okhttp3.*;
import org.junit.jupiter.api.Test;
import java.net.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
class PublicFileHttpClientTest {
    @Test void loopbackPrivateReservedAndIpv6LocalAddressesAreRejected() throws Exception {
        for(String ip:List.of("127.0.0.1","0.0.0.0","10.1.2.3","172.16.0.1","192.168.1.1","169.254.169.254","100.64.0.1","198.18.0.1","224.0.0.1","::1","fc00::1","fe80::1","::ffff:127.0.0.1","64:ff9b::7f00:1"))
            assertThrows(RuntimeException.class,() -> PublicFileHttpClient.requirePublic(InetAddress.getByName(ip)),ip);
        PublicFileHttpClient.requirePublic(InetAddress.getByName("8.8.8.8"));
        PublicFileHttpClient.requirePublic(InetAddress.getByName("2606:4700:4700::1111"));
    }
    @Test void credentialsAreRejectedAndPrivateUrlNeverReachesNetwork() {
        var calls=new AtomicInteger();
        var http=new OkHttpClient.Builder().addInterceptor(chain -> { calls.incrementAndGet(); throw new AssertionError("must not connect"); }).build();
        var client=new PublicFileHttpClient(http);
        assertThrows(RuntimeException.class,() -> client.openStream("http://127.0.0.1/file",Map.of(),100));
        assertThrows(RuntimeException.class,() -> client.openStream("http://user:secret@8.8.8.8/file",Map.of(),100));
        assertEquals(0,calls.get());
    }
    @Test void redirectToPrivateNetworkIsClosedAndRejectedBeforeSecondRequest() {
        var calls=new AtomicInteger(); var closed=new AtomicInteger();
        var http=new OkHttpClient.Builder().addInterceptor(chain -> {
            calls.incrementAndGet();
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(302).message("redirect")
                .header("Location","http://127.0.0.1/private").body(new ResponseBody() {
                    final okio.Buffer source=new okio.Buffer();
                    public MediaType contentType(){return null;} public long contentLength(){return 0;} public okio.BufferedSource source(){return source;}
                    @Override public void close(){closed.incrementAndGet();super.close();}
                }).build();
        }).build();
        assertThrows(RuntimeException.class,() -> new PublicFileHttpClient(http).get("http://8.8.8.8/file",Map.of()));
        assertEquals(1,calls.get()); assertEquals(1,closed.get());
    }
    @Test void redirectLoopIsBoundedAndErrorsNeverIncludeResponseBody() {
        var calls=new AtomicInteger();
        var redirect=new OkHttpClient.Builder().addInterceptor(chain -> { calls.incrementAndGet(); return response(chain.request(),302,"Location","http://8.8.4.4/next","x"); }).build();
        assertThrows(RuntimeException.class,() -> new PublicFileHttpClient(redirect).head("http://8.8.8.8/file",Map.of())); assertEquals(6,calls.get());
        var error=new OkHttpClient.Builder().addInterceptor(chain -> response(chain.request(),500,"X-Test","x","password=secret")).build();
        var failure=assertThrows(RuntimeException.class,() -> new PublicFileHttpClient(error).get("http://8.8.8.8/file",Map.of()));
        assertFalse(failure.getMessage().contains("secret"));
    }
    Response response(Request req,int status,String header,String value,String body) {
        return new Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(status).message("test").header(header,value)
            .body(ResponseBody.create(body,MediaType.get("text/plain"))).build();
    }
    @Test void streamingLimitWorksWithoutContentLengthAndResponseCanBeClosed() throws Exception {
        var http=new OkHttpClient.Builder().addInterceptor(chain -> response(chain.request(),200,"X-Test","x","123456789")).build();
        try(var stream=new PublicFileHttpClient(http).openStream("http://8.8.8.8/file",Map.of(),4)) {
            assertThrows(Exception.class,() -> stream.bodyStream().readAllBytes());
        }
    }
    @Test void actualDnsResolverRejectsLocalResults() throws Exception {
        var client=new PublicFileHttpClient(new OkHttpClient());
        var http=(OkHttpClient)org.springframework.test.util.ReflectionTestUtils.getField(client,"client");
        assertNotNull(http); assertThrows(RuntimeException.class,() -> http.dns().lookup("localhost"));
    }

}
