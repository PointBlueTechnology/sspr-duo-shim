package duoshim.cluster;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Sends a forwarded request to another node and returns its response. */
public interface PeerClient {

    /**
     * @param base the target node's base URL (scheme, host, port, context path)
     * @throws UnreachableException when no connection could be made, so the node never saw the request
     * @throws IOException for any other failure, including a timeout after the request was sent
     */
    Response send(URI base, Request request) throws IOException;

    /** The connection itself failed: the target node cannot have received the request. */
    final class UnreachableException extends IOException {
        private static final long serialVersionUID = 1L;

        public UnreachableException(Throwable cause) {
            super(cause.getClass().getSimpleName(), cause);
        }
    }

    /** A forwarded request. {@code form} is the query (GET) or body (POST). */
    final class Request {
        public final String method;
        public final String path;
        public final String form;
        public final Map<String, String> headers;

        public Request(String method, String path, String form, Map<String, String> headers) {
            this.method = method;
            this.path = path;
            this.form = form;
            this.headers = Map.copyOf(headers);
        }
    }

    /** The owner node's response. Header names are lower case. */
    final class Response {
        public final int status;
        public final Map<String, List<String>> headers;
        public final String body;

        public Response(int status, Map<String, List<String>> headers, String body) {
            this.status = status;
            this.headers = headers;
            this.body = body;
        }

        public List<String> header(String name) {
            return headers.getOrDefault(name.toLowerCase(Locale.ROOT), List.of());
        }
    }
}
