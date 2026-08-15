package com.oai.frameloopcaster;

import android.net.Uri;

import org.json.JSONObject;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.parsers.DocumentBuilderFactory;

final class UpnpRenderer {
    static final String DLNA_CONTENT_FEATURES =
            "DLNA.ORG_PN=AVC_TS_MP_HD_AAC_ISO;" +
            "DLNA.ORG_OP=00;DLNA.ORG_CI=1;" +
            "DLNA.ORG_FLAGS=ED100000000000000000000000000000";
    static final String DLNA_PROTOCOL_INFO =
            "http-get:*:video/mpeg:" + DLNA_CONTENT_FEATURES;

    final String friendlyName;
    final String location;
    final String avTransportControlUrl;
    final OutputSpec outputSpec;

    UpnpRenderer(String friendlyName, String location, String avTransportControlUrl,
                 OutputSpec outputSpec) {
        this.friendlyName = friendlyName;
        this.location = location;
        this.avTransportControlUrl = avTransportControlUrl;
        this.outputSpec = outputSpec == null ? OutputSpec.FALLBACK : outputSpec;
    }

    static UpnpRenderer fromDescription(String location) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(location).openConnection();
        c.setConnectTimeout(2500);
        c.setReadTimeout(3000);
        c.setRequestProperty("Connection", "close");
        String xml;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            xml = sb.toString();
        } finally {
            c.disconnect();
        }

        // Android's bundled Harmony parser does not implement the Xerces feature used by many
        // desktop JVMs to reject doctypes. Reject dangerous declarations before parsing instead,
        // then enable the feature as an additional guard only on runtimes that support it.
        String upperXml = xml.toUpperCase(Locale.ROOT);
        if (upperXml.contains("<!DOCTYPE") || upperXml.contains("<!ENTITY")) {
            throw new IllegalArgumentException("Unsafe declarations in UPnP device description");
        }
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(false);
        f.setExpandEntityReferences(false);
        try {
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        } catch (Exception unsupportedOnAndroid) {
            // The explicit declaration check above provides the equivalent protection.
        }
        Document d = f.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));

        String friendly = textOfFirst(d, "friendlyName");
        String manufacturer = textOfFirst(d, "manufacturer");
        NodeList services = d.getElementsByTagName("service");
        String control = null;
        for (int i = 0; i < services.getLength(); i++) {
            Node n = services.item(i);
            if (!(n instanceof Element)) continue;
            Element e = (Element) n;
            String type = textOfChild(e, "serviceType");
            if (type != null && type.contains(":service:AVTransport:")) {
                control = textOfChild(e, "controlURL");
                break;
            }
        }
        if (control == null) throw new IllegalStateException("No AVTransport service");
        String absolute = URI.create(location).resolve(control).toString();
        if (friendly == null || friendly.isBlank()) friendly = Uri.parse(location).getHost();

        int[] displaySize = displaySizeFromDescription(d);
        if (displaySize == null && ((manufacturer != null && manufacturer.toLowerCase(Locale.ROOT).contains("samsung")) ||
                friendly.toLowerCase(Locale.ROOT).contains("samsung"))) {
            displaySize = displaySizeFromSamsungApi(location);
        }
        OutputSpec output = displaySize == null
                ? OutputSpec.FALLBACK
                : OutputSpec.fromReportedSize(displaySize[0], displaySize[1], true);
        return new UpnpRenderer(friendly, location, absolute, output);
    }

    String formatSummary() {
        return outputSpec.summary();
    }

    void setUri(String mediaUrl) throws Exception {
        String didl = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
                "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
                "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">" +
                "<item id=\"0\" parentID=\"-1\" restricted=\"1\">" +
                "<dc:title>Frame Loop</dc:title><upnp:class>object.item.videoItem</upnp:class>" +
                "<res protocolInfo=\"" + DLNA_PROTOCOL_INFO + "\">" +
                xmlEscape(mediaUrl) + "</res></item></DIDL-Lite>";
        String body = "<InstanceID>0</InstanceID>" +
                "<CurrentURI>" + xmlEscape(mediaUrl) + "</CurrentURI>" +
                "<CurrentURIMetaData>" + xmlEscape(didl) + "</CurrentURIMetaData>";
        try {
            soap("SetAVTransportURI", body);
        } catch (Exception withMetadata) {
            // Some older Samsung renderers are pickier about DIDL metadata than about the media URL itself.
            String fallback = "<InstanceID>0</InstanceID>" +
                    "<CurrentURI>" + xmlEscape(mediaUrl) + "</CurrentURI>" +
                    "<CurrentURIMetaData></CurrentURIMetaData>";
            try {
                soap("SetAVTransportURI", fallback);
            } catch (Exception withoutMetadata) {
                withoutMetadata.addSuppressed(withMetadata);
                throw withoutMetadata;
            }
        }
    }

    void play() throws Exception {
        soap("Play", "<InstanceID>0</InstanceID><Speed>1</Speed>");
    }

    void playAndWaitUntilPlaying() throws Exception {
        Exception lastError = null;
        String lastState = "UNKNOWN";
        for (int attempt = 0; attempt < 7; attempt++) {
            if (attempt > 0) Thread.sleep(350L + attempt * 150L);
            try {
                play();
                lastError = null;
            } catch (Exception error) {
                lastError = error;
            }

            // Samsung may reject Play with HTTP 500 while SetAVTransportURI is still
            // TRANSITIONING, or acknowledge Play before it has actually entered PLAYING.
            // Keep the new HTTP pipeline alive while polling and retrying.
            for (int poll = 0; poll < 3; poll++) {
                Thread.sleep(300L);
                try {
                    lastState = transportState();
                    if ("PLAYING".equalsIgnoreCase(lastState)) return;
                } catch (Exception stateError) {
                    if (lastError == null) lastError = stateError;
                }
            }
        }
        IllegalStateException failure = new IllegalStateException(
                "TV did not enter PLAYING (last state: " + lastState + ")");
        if (lastError != null) failure.addSuppressed(lastError);
        throw failure;
    }

    void stop() throws Exception {
        soap("Stop", "<InstanceID>0</InstanceID>");
    }

    private String transportState() throws Exception {
        String response = soap("GetTransportInfo", "<InstanceID>0</InstanceID>");
        String state = xmlValue(response, "CurrentTransportState");
        return state == null ? "UNKNOWN" : state;
    }

    private String soap(String action, String inner) throws Exception {
        String envelope = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
                "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                "<s:Body><u:" + action + " xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">" +
                inner + "</u:" + action + "></s:Body></s:Envelope>";

        byte[] payload = envelope.getBytes(StandardCharsets.UTF_8);
        HttpURLConnection c = (HttpURLConnection) new URL(avTransportControlUrl).openConnection();
        c.setConnectTimeout(4000);
        // Older Samsung renderers may synchronously probe the media URL before acknowledging the
        // SOAP action, especially for SetAVTransportURI and the first Play.
        c.setReadTimeout(12_000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
        c.setRequestProperty("SOAPACTION", "\"urn:schemas-upnp-org:service:AVTransport:1#" + action + "\"");
        c.setRequestProperty("Content-Length", Integer.toString(payload.length));
        try (OutputStream out = c.getOutputStream()) {
            out.write(payload);
        }
        int code = c.getResponseCode();
        if (code < 200 || code >= 300) {
            String msg = c.getResponseMessage();
            c.disconnect();
            throw new IllegalStateException(String.format(Locale.US, "UPnP %s failed: HTTP %d %s", action, code, msg));
        }
        String response;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                c.getInputStream(), StandardCharsets.UTF_8))) {
            StringBuilder value = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) value.append(line);
            response = value.toString();
        } finally {
            c.disconnect();
        }
        return response;
    }

    @Override public String toString() { return friendlyName; }

    private static String textOfFirst(Document d, String tag) {
        NodeList list = d.getElementsByTagName(tag);
        return list.getLength() == 0 ? null : list.item(0).getTextContent().trim();
    }

    private static String textOfChild(Element e, String tag) {
        NodeList list = e.getElementsByTagName(tag);
        return list.getLength() == 0 ? null : list.item(0).getTextContent().trim();
    }

    private static int[] displaySizeFromDescription(Document document) {
        String[][] dimensionTags = new String[][] {
                {"screenWidth", "screenHeight"},
                {"displayWidth", "displayHeight"},
                {"X_ScreenWidth", "X_ScreenHeight"}
        };
        for (String[] pair : dimensionTags) {
            int width = positiveInt(textOfFirst(document, pair[0]));
            int height = positiveInt(textOfFirst(document, pair[1]));
            if (width > 0 && height > 0) return new int[] {width, height};
        }
        String[] resolutionTags = new String[] {
                "resolution", "displayResolution", "X_Resolution"
        };
        for (String tag : resolutionTags) {
            int[] parsed = parseResolution(textOfFirst(document, tag));
            if (parsed != null) return parsed;
        }
        return null;
    }

    private static int[] displaySizeFromSamsungApi(String descriptionLocation) {
        HttpURLConnection connection = null;
        try {
            URI description = URI.create(descriptionLocation);
            URL endpoint = new URL("http", description.getHost(), 8001, "/api/v2/");
            connection = (HttpURLConnection) endpoint.openConnection();
            connection.setConnectTimeout(900);
            connection.setReadTimeout(1200);
            connection.setRequestProperty("Connection", "close");
            String json;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    connection.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder value = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) value.append(line);
                json = value.toString();
            }
            JSONObject root = new JSONObject(json);
            JSONObject device = root.optJSONObject("device");
            if (device == null) return null;
            return parseResolution(device.optString("resolution", null));
        } catch (Exception ignored) {
            return null;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static int[] parseResolution(String value) {
        if (value == null) return null;
        Matcher matcher = Pattern.compile("(?i)(\\d{3,5})\\s*[x×]\\s*(\\d{3,5})").matcher(value);
        if (!matcher.find()) return null;
        int width = positiveInt(matcher.group(1));
        int height = positiveInt(matcher.group(2));
        return width > 0 && height > 0 ? new int[] {width, height} : null;
    }

    private static int positiveInt(String value) {
        if (value == null) return -1;
        try {
            int parsed = Integer.parseInt(value.trim());
            return parsed > 0 ? parsed : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static String xmlEscape(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    private static String xmlValue(String xml, String tag) {
        if (xml == null) return null;
        String open = "<" + tag + ">";
        String close = "</" + tag + ">";
        int start = xml.indexOf(open);
        if (start < 0) return null;
        start += open.length();
        int end = xml.indexOf(close, start);
        return end < 0 ? null : xml.substring(start, end).trim();
    }
}
