package dev.onvoid.webrtc.sfu.enums;

public enum VideoDefinitionEnum {

    STANDARD(1, "标清"),

    HIGH(2, "高清"),

    ULTRACLEAR(3, "超清");


    private int type;

    private String name;


    VideoDefinitionEnum(int type, String name) {
        this.type = type;
        this.name = name;
    }

    public int getType() {
        return this.type;
    }

    public String getName() {
        return this.name;
    }

    public static VideoDefinitionEnum getName(int type) {
        for(VideoDefinitionEnum  videoDefinition : values()) {
            if (videoDefinition.type == type) {
                return videoDefinition;
            }
        }
        return null;
    }


}
