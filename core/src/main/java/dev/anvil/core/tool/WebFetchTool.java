package dev.anvil.core.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import dev.anvil.core.permission.PermissionKind;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SSRF-safe read-only HTTP GET tool that fetches public web pages and converts HTML to plain text.
 */
public final class WebFetchTool implements Tool {

	public static final String TOOL_NAME = "web_fetch";
	public static final int MAX_BODY_BYTES = 2_000_000;
	private static final int MAX_CHARS_LIMIT = 20_000;
	private static final int MAX_REDIRECTS = 5;
	private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
	private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);

	private static final Pattern SCRIPT_PATTERN = Pattern.compile(
			"<script\\b[^>]*>.*?(?:</script>|$)",
			Pattern.CASE_INSENSITIVE | Pattern.DOTALL
	);
	private static final Pattern STYLE_PATTERN = Pattern.compile(
			"<style\\b[^>]*>.*?(?:</style>|$)",
			Pattern.CASE_INSENSITIVE | Pattern.DOTALL
	);
	private static final Pattern COMMENT_PATTERN = Pattern.compile(
			"<!--.*?-->",
			Pattern.DOTALL
	);
	private static final Pattern BLOCK_BREAK_PATTERN = Pattern.compile(
			"</?(?:br|p|div|li|tr|h[1-6]|blockquote|section|article|header|footer|pre|table)\\b[^>]*>",
			Pattern.CASE_INSENSITIVE
	);
	private static final Pattern TAG_PATTERN = Pattern.compile("<[^>]+>");
	private static final Pattern HORIZONTAL_WS_PATTERN = Pattern.compile("[ \\t\\x0B\\f\\r]+");
	private static final Pattern NEWLINE_SPACES_PATTERN = Pattern.compile(" *\\n *");
	private static final Pattern MULTIPLE_NEWLINES_PATTERN = Pattern.compile("\\n{3,}");
	private static final Pattern CHARSET_PATTERN = Pattern.compile(
			"charset=\\s*\"?([A-Za-z0-9._-]+)\"?",
			Pattern.CASE_INSENSITIVE
	);

	private final HttpClient httpClient;

	public WebFetchTool() {
		this(HttpClient.newBuilder()
				.connectTimeout(CONNECT_TIMEOUT)
				.followRedirects(HttpClient.Redirect.NEVER)
				.build());
	}

	WebFetchTool(HttpClient httpClient) {
		this.httpClient = httpClient;
	}

	@Override
	public String name() {
		return TOOL_NAME;
	}

	@Override
	public String description() {
		return "Fetch a public HTTP/HTTPS web page (read-only GET) and return readable plain text.";
	}

	@Override
	public JsonObject parametersSchema() {
		JsonObject properties = new JsonObject();

		JsonObject urlProp = new JsonObject();
		urlProp.addProperty("type", "string");
		urlProp.addProperty("description", "Public http:// or https:// URL to fetch.");
		properties.add("url", urlProp);

		JsonObject maxCharsProp = new JsonObject();
		maxCharsProp.addProperty("type", "integer");
		maxCharsProp.addProperty(
				"description",
				"Maximum characters to return (default " + ToolResult.DEFAULT_MAX_CHARS
						+ ", max " + MAX_CHARS_LIMIT + ")."
		);
		properties.add("max_chars", maxCharsProp);

		JsonObject offsetProp = new JsonObject();
		offsetProp.addProperty("type", "integer");
		offsetProp.addProperty("description", "Character position to start from, to read further into a long page.");
		properties.add("offset", offsetProp);

		JsonObject schema = new JsonObject();
		schema.addProperty("type", "object");
		schema.add("properties", properties);
		JsonArray required = new JsonArray();
		required.add("url");
		schema.add("required", required);
		return schema;
	}

	/** The tool already cuts to {@code max_chars}, so the loop only has to leave room for that plus the header. */
	@Override
	public OutputLimit outputLimit() {
		return new OutputLimit(MAX_CHARS_LIMIT + 1_000, OutputLimit.Keep.HEAD, "Use offset to read further.");
	}

	@Override
	public PermissionKind permissionKind() {
		return PermissionKind.READ;
	}

	@Override
	public ToolResult execute(JsonObject arguments, ToolContext context) {
		ToolContext ctx = context == null ? ToolContext.noop() : context;
		if (ctx.isCancelled()) {
			return ToolResult.error("Cancelled.");
		}
		if (arguments == null || !arguments.has("url") || !arguments.get("url").isJsonPrimitive()
				|| !arguments.getAsJsonPrimitive("url").isString()) {
			return ToolResult.error("Missing required string argument 'url'.");
		}
		String rawUrl = arguments.get("url").getAsString();
		int maxChars = parseMaxChars(arguments);

		URI currentUri;
		try {
			currentUri = validateUrl(rawUrl);
		} catch (IllegalArgumentException e) {
			return ToolResult.error("Invalid URL: " + e.getMessage());
		}

		try {
			for (int redirects = 0; redirects <= MAX_REDIRECTS; redirects++) {
				if (ctx.isCancelled()) {
					return ToolResult.error("Cancelled.");
				}
				HttpRequest request = HttpRequest.newBuilder(currentUri)
						.timeout(REQUEST_TIMEOUT)
						.header("User-Agent", "Anvil/1.0")
						.header("Accept", "text/html, text/plain, application/json;q=0.9, */*;q=0.5")
						.GET()
						.build();

				HttpResponse<InputStream> response = httpClient.send(
						request,
						HttpResponse.BodyHandlers.ofInputStream()
				);
				int status = response.statusCode();
				if (isRedirect(status)) {
					try (InputStream redirectBody = response.body()) {
						redirectBody.readNBytes(256);
					}
					Optional<String> location = response.headers().firstValue("location");
					if (location.isEmpty()) {
						return ToolResult.error("Redirect response (" + status + ") missing Location header.");
					}
					if (redirects == MAX_REDIRECTS) {
						return ToolResult.error("Too many redirects (max " + MAX_REDIRECTS + ").");
					}
					URI nextUri = validateUrl(currentUri.resolve(location.get().trim()).toString());
					if ("https".equalsIgnoreCase(currentUri.getScheme()) && "http".equalsIgnoreCase(nextUri.getScheme())) {
						return ToolResult.error("Refusing https-to-http redirect downgrade.");
					}
					currentUri = nextUri;
					continue;
				}

				byte[] bodyBytes;
				boolean bodyCapped;
				try (InputStream in = response.body()) {
					ReadResult readResult = readBounded(in, MAX_BODY_BYTES, ctx);
					if (readResult == null) {
						return ToolResult.error("Cancelled.");
					}
					bodyBytes = readResult.bytes();
					bodyCapped = readResult.capped();
				}

				String contentType = response.headers().firstValue("content-type").orElse("");
				Charset charset = detectCharset(contentType);
				String decoded = new String(bodyBytes, charset);
				String text = isHtmlContentType(contentType, decoded) ? htmlToText(decoded) : decoded.trim();

				if (status < 200 || status >= 300) {
					String message = "HTTP " + status + " for " + currentUri
							+ (text.isEmpty() ? "" : "\n\n" + text);
					return ToolResult.error(message).truncateTo(maxChars);
				}

				StringBuilder out = new StringBuilder();
				out.append("URL: ").append(currentUri).append('\n');
				out.append("Status: ").append(status).append('\n');
				if (bodyCapped) {
					out.append("Note: response body capped at ").append(MAX_BODY_BYTES).append(" bytes.\n");
				}
				if (!text.isEmpty()) {
					out.append('\n').append(page(text, parseOffset(arguments), maxChars));
				}
				return ToolResult.ok(out.toString());
			}
			return ToolResult.error("Too many redirects (max " + MAX_REDIRECTS + ").");
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return ToolResult.error("Cancelled.");
		} catch (IllegalArgumentException e) {
			return ToolResult.error("Blocked URL: " + e.getMessage());
		} catch (IOException e) {
			return ToolResult.error("Fetch failed: " + e.getMessage());
		}
	}

	/** At most {@code maxChars} of {@code text} from {@code offset}, saying where to continue. */
	static String page(String text, int offset, int maxChars) {
		int start = Math.min(offset, text.length());
		int end = (int) Math.min(text.length(), (long) start + maxChars);
		String slice = text.substring(start, end);
		if (start == 0 && end == text.length()) {
			return slice;
		}
		String next = end < text.length()
				? " Call web_fetch again with offset=" + end + " for the rest."
				: " That is the end of the page.";
		return slice + "\n\n[Showing characters " + start + "-" + end + " of " + text.length() + "." + next + "]";
	}

	private static int parseOffset(JsonObject arguments) {
		if (!arguments.has("offset") || !arguments.get("offset").isJsonPrimitive()) {
			return 0;
		}
		try {
			return Math.max(0, arguments.get("offset").getAsInt());
		} catch (NumberFormatException e) {
			return 0;
		}
	}

	/**
	 * Validates that {@code rawUrl} uses http/https and does not resolve to localhost, loopback,
	 * link-local, multicast, or private RFC1918/ULA IP ranges.
	 */
	public static URI validateUrl(String rawUrl) {
		if (rawUrl == null || rawUrl.isBlank()) {
			throw new IllegalArgumentException("URL must not be blank.");
		}
		URI uri;
		try {
			uri = URI.create(rawUrl.trim());
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("Malformed URL: " + e.getMessage(), e);
		}
		String scheme = uri.getScheme();
		if (scheme == null) {
			throw new IllegalArgumentException("URL must include http:// or https:// scheme.");
		}
		String lowerScheme = scheme.toLowerCase(Locale.ROOT);
		if (!lowerScheme.equals("http") && !lowerScheme.equals("https")) {
			throw new IllegalArgumentException("Unsupported URL scheme: " + scheme);
		}
		String host = uri.getHost();
		if (host == null || host.isBlank()) {
			throw new IllegalArgumentException("URL must include a host.");
		}
		String lowerHost = host.toLowerCase(Locale.ROOT);
		if (lowerHost.equals("localhost") || lowerHost.endsWith(".localhost")) {
			throw new IllegalArgumentException("Blocked host: " + host);
		}

		InetAddress[] addresses;
		try {
			addresses = InetAddress.getAllByName(host);
		} catch (UnknownHostException e) {
			throw new IllegalArgumentException("Could not resolve host: " + host, e);
		}
		if (addresses.length == 0) {
			throw new IllegalArgumentException("Host resolved to no addresses: " + host);
		}
		for (InetAddress address : addresses) {
			if (isBlockedAddress(address)) {
				throw new IllegalArgumentException(
						"Blocked non-public address for host " + host + ": " + address.getHostAddress()
				);
			}
		}
		return uri;
	}

	static boolean isBlockedAddress(InetAddress address) {
		if (address.isAnyLocalAddress()
				|| address.isLoopbackAddress()
				|| address.isLinkLocalAddress()
				|| address.isSiteLocalAddress()
				|| address.isMulticastAddress()) {
			return true;
		}
		byte[] bytes = address.getAddress();
		if (bytes.length == 4) {
			return isBlockedIpv4(bytes[0] & 0xFF, bytes[1] & 0xFF);
		} else if (bytes.length == 16) {
			int b0 = bytes[0] & 0xFF;
			int b1 = bytes[1] & 0xFF;
			// fc00::/7 (IPv6 unique local addresses)
			if ((b0 & 0xFE) == 0xFC) {
				return true;
			}
			// 64:ff9b::/96 (NAT64) and 2002::/16 (6to4)
			if ((b0 == 0x00 && b1 == 0x64 && (bytes[2] & 0xFF) == 0xFF && (bytes[3] & 0xFF) == 0x9B)
					|| (b0 == 0x20 && b1 == 0x02)) {
				return true;
			}
			// Unwrap IPv4-mapped IPv6 addresses (::ffff:0:0/96) and re-check as IPv4.
			boolean isV4Mapped = true;
			for (int i = 0; i < 10; i++) {
				if (bytes[i] != 0) {
					isV4Mapped = false;
					break;
				}
			}
			if (isV4Mapped && (bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF) {
				return isBlockedIpv4(bytes[12] & 0xFF, bytes[13] & 0xFF);
			}
		}
		return false;
	}

	private static boolean isBlockedIpv4(int b0, int b1) {
		// 0.0.0.0/8, 10.0.0.0/8, 127.0.0.0/8, 240.0.0.0/4 (incl. 255.255.255.255)
		if (b0 == 0 || b0 == 10 || b0 == 127 || b0 >= 240) {
			return true;
		}
		// 100.64.0.0/10 (CGNAT)
		if (b0 == 100 && b1 >= 64 && b1 <= 127) {
			return true;
		}
		// 169.254.0.0/16 (link-local)
		if (b0 == 169 && b1 == 254) {
			return true;
		}
		// 172.16.0.0/12 (RFC1918)
		if (b0 == 172 && b1 >= 16 && b1 <= 31) {
			return true;
		}
		// 192.168.0.0/16 (RFC1918)
		return b0 == 192 && b1 == 168;
	}

	/**
	 * Strips script/style/comment blocks and HTML tags, decodes common entities, and normalizes whitespace.
	 */
	public static String htmlToText(String html) {
		if (html == null || html.isEmpty()) {
			return "";
		}
		String text = SCRIPT_PATTERN.matcher(html).replaceAll(" ");
		text = STYLE_PATTERN.matcher(text).replaceAll(" ");
		text = COMMENT_PATTERN.matcher(text).replaceAll(" ");
		text = BLOCK_BREAK_PATTERN.matcher(text).replaceAll("\n");
		text = TAG_PATTERN.matcher(text).replaceAll(" ");
		text = decodeEntities(text);
		text = HORIZONTAL_WS_PATTERN.matcher(text).replaceAll(" ");
		text = NEWLINE_SPACES_PATTERN.matcher(text).replaceAll("\n");
		text = MULTIPLE_NEWLINES_PATTERN.matcher(text).replaceAll("\n\n");
		return text.trim();
	}

	private static String decodeEntities(String input) {
		return input
				.replace("&nbsp;", " ")
				.replace("&lt;", "<")
				.replace("&gt;", ">")
				.replace("&quot;", "\"")
				.replace("&#39;", "'")
				.replace("&apos;", "'")
				.replace("&amp;", "&");
	}

	private static int parseMaxChars(JsonObject arguments) {
		if (!arguments.has("max_chars") || arguments.get("max_chars").isJsonNull()) {
			return ToolResult.DEFAULT_MAX_CHARS;
		}
		int value = arguments.get("max_chars").getAsInt();
		if (value <= 0) {
			return ToolResult.DEFAULT_MAX_CHARS;
		}
		return Math.min(value, MAX_CHARS_LIMIT);
	}

	private static boolean isRedirect(int status) {
		return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
	}

	private static boolean isHtmlContentType(String contentType, String body) {
		String lower = contentType.toLowerCase(Locale.ROOT);
		if (lower.contains("text/html") || lower.contains("application/xhtml")) {
			return true;
		}
		if (!lower.isEmpty()) {
			return false;
		}
		String trimmed = body.stripLeading().toLowerCase(Locale.ROOT);
		return trimmed.startsWith("<!doctype html") || trimmed.startsWith("<html");
	}

	private static Charset detectCharset(String contentType) {
		Matcher matcher = CHARSET_PATTERN.matcher(contentType);
		if (matcher.find()) {
			String name = matcher.group(1);
			try {
				return Charset.forName(name);
			} catch (IllegalArgumentException ignored) {
				// Fall back to UTF-8.
			}
		}
		return StandardCharsets.UTF_8;
	}

	private static ReadResult readBounded(InputStream in, int maxBytes, ToolContext context) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
		byte[] buffer = new byte[4096];
		int total = 0;
		boolean capped = false;
		while (total < maxBytes) {
			if (context.isCancelled()) {
				return null;
			}
			int toRead = Math.min(buffer.length, maxBytes - total);
			int read = in.read(buffer, 0, toRead);
			if (read == -1) {
				break;
			}
			out.write(buffer, 0, read);
			total += read;
		}
		if (total == maxBytes && in.read() != -1) {
			capped = true;
		}
		return new ReadResult(out.toByteArray(), capped);
	}

	private record ReadResult(byte[] bytes, boolean capped) {}
}
