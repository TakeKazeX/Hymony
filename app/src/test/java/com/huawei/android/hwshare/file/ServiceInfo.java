package com.huawei.android.hwshare.file;

import java.io.Serializable;

/** The class Huawei Share serializes for a service card, with the same name, version and fields. */
public class ServiceInfo implements Serializable {
    private static final long serialVersionUID = -6060751732891231063L;
    public byte[] mAbilityIcon;
    public String mAbilityLabel;
    public String mAbilityName;
    public String mBundleName;
    public String mExtra1;
    public String mExtra2;
    public int mFormDimension;
    public String mFormName;
    public String mLink;
    public String mMineType;
    public String mModuleName;
    public String mOwnString;
    public String mPreviewContent;
    public byte[] mPreviewPicture;
    public String mPreviewTitle;
    public int mSaInfoType;
    public String mSenderDeviceName;
}
