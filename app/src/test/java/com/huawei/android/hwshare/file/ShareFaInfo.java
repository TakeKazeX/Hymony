package com.huawei.android.hwshare.file;

import java.io.Serializable;

/** The class Huawei Share serializes for an app service, with the same name, version and fields. */
public class ShareFaInfo implements Serializable {
    private static final long serialVersionUID = -380803394473821486L;
    public int mSendFaType;
    public byte[] mSenderAppIcon;
    public String mSenderAppName;
    public String mSenderName;
    public String mSenderPkgName;
    public String mSharingAbilityName;
    public String mSharingContentInfo;
    public String mSharingExtraInfo;
    public byte[] mSharingPicture;
}
