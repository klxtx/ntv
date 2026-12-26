package xiao.bu.tv;

/**
 * A discovered DLNA MediaRenderer (a smart TV) and the endpoint we need to
 * control its AVTransport service. Pure data holder, no Android framework deps.
 */
final class DlnaDevice {
    final String uuid;
    final String friendlyName;
    final String modelName;
    /** Full URL of the AVTransport SOAP control endpoint, e.g. http://192.168.1.9:80/avt/control */
    final String controlUrl;

    DlnaDevice(String uuid, String friendlyName, String modelName, String controlUrl) {
        this.uuid = uuid == null ? "" : uuid;
        this.friendlyName = friendlyName == null || friendlyName.length() == 0
                ? "未命名电视" : friendlyName;
        this.modelName = modelName == null ? "" : modelName;
        this.controlUrl = controlUrl == null ? "" : controlUrl;
    }

    boolean valid() {
        return controlUrl.startsWith("http://") || controlUrl.startsWith("https://");
    }

    @Override public String toString() {
        return friendlyName;
    }
}
