package com.huawei.android.hwshare.file;

import java.io.Serializable;

/** The class Huawei Share serializes for a link, with the same name, version and fields, to check our encoding against Java's. */
public class DirectArrivalUriInfo implements Serializable {
    private static final long serialVersionUID = 4155957984464590868L;
    public int mSendDirectArrivalType = 1;
    public byte[] mSenderAppIcon;
    public String mSenderAppName;
    public String mSenderName;
    public String mSenderPkgName;
    public String mSharingContentInfo;
    public String mSharingDescription;
    public String mSharingExtraInfo;
    public String mSharingExtraInfo2;
    public byte[] mSharingPicture;
}
