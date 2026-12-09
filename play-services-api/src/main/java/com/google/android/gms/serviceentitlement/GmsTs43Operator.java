/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.serviceentitlement;

import android.os.Parcel;

import androidx.annotation.NonNull;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

import org.microg.gms.common.Hide;

import java.util.List;

/**
 * A TS.43 ODSA operation. Google Messages sends {@code AcquireTemporaryToken} with the target
 * {@code GetSubscriberInfo}; the other fields are the ODSA companion and primary device parameters, sent only when
 * non-empty.
 */
@Hide
@SafeParcelable.Class
public class GmsTs43Operator extends AbstractSafeParcelable {
    /** The ODSA operation, such as {@code AcquireTemporaryToken}. */
    @Field(1)
    public final String operation;
    /** The operation type, or -1 for none. */
    @Field(2)
    public final int operationType;
    /** The operations the temporary token may be used for. */
    @Field(3)
    public final List<String> operationTargets;
    @Field(4)
    public final String companionTerminalId;
    @Field(5)
    public final String companionTerminalVendor;
    @Field(6)
    public final String companionTerminalModel;
    @Field(7)
    public final String companionTerminalSoftwareVersion;
    @Field(8)
    public final String companionTerminalFriendlyName;
    @Field(9)
    public final String companionTerminalService;
    @Field(10)
    public final String companionTerminalIccid;
    @Field(11)
    public final String companionTerminalEid;
    /** This SIM's ICCID. */
    @Field(12)
    public final String terminalIccid;
    @Field(13)
    public final String terminalEid;
    @Field(14)
    public final String targetTerminalId;
    @Field(15)
    public final List<String> targetTerminalIds;
    @Field(16)
    public final String targetTerminalIccid;
    @Field(17)
    public final String targetTerminalEid;
    @Field(18)
    public final String targetTerminalSerialNumber;
    @Field(19)
    public final String targetTerminalModel;
    @Field(20)
    public final String oldTerminalId;
    @Field(21)
    public final String oldTerminalIccid;
    /** The answer to a server message ({@code MSG_response}). */
    @Field(22)
    public final String messageResponse;
    /** The button the user picked on a server message ({@code MSG_btn}). */
    @Field(23)
    public final String messageButton;

    @Constructor
    public GmsTs43Operator(@Param(1) String operation, @Param(2) int operationType,
                           @Param(3) List<String> operationTargets, @Param(4) String companionTerminalId,
                           @Param(5) String companionTerminalVendor, @Param(6) String companionTerminalModel,
                           @Param(7) String companionTerminalSoftwareVersion,
                           @Param(8) String companionTerminalFriendlyName, @Param(9) String companionTerminalService,
                           @Param(10) String companionTerminalIccid, @Param(11) String companionTerminalEid,
                           @Param(12) String terminalIccid, @Param(13) String terminalEid,
                           @Param(14) String targetTerminalId, @Param(15) List<String> targetTerminalIds,
                           @Param(16) String targetTerminalIccid, @Param(17) String targetTerminalEid,
                           @Param(18) String targetTerminalSerialNumber, @Param(19) String targetTerminalModel,
                           @Param(20) String oldTerminalId, @Param(21) String oldTerminalIccid,
                           @Param(22) String messageResponse, @Param(23) String messageButton) {
        this.operation = operation;
        this.operationType = operationType;
        this.operationTargets = operationTargets;
        this.companionTerminalId = companionTerminalId;
        this.companionTerminalVendor = companionTerminalVendor;
        this.companionTerminalModel = companionTerminalModel;
        this.companionTerminalSoftwareVersion = companionTerminalSoftwareVersion;
        this.companionTerminalFriendlyName = companionTerminalFriendlyName;
        this.companionTerminalService = companionTerminalService;
        this.companionTerminalIccid = companionTerminalIccid;
        this.companionTerminalEid = companionTerminalEid;
        this.terminalIccid = terminalIccid;
        this.terminalEid = terminalEid;
        this.targetTerminalId = targetTerminalId;
        this.targetTerminalIds = targetTerminalIds;
        this.targetTerminalIccid = targetTerminalIccid;
        this.targetTerminalEid = targetTerminalEid;
        this.targetTerminalSerialNumber = targetTerminalSerialNumber;
        this.targetTerminalModel = targetTerminalModel;
        this.oldTerminalId = oldTerminalId;
        this.oldTerminalIccid = oldTerminalIccid;
        this.messageResponse = messageResponse;
        this.messageButton = messageButton;
    }

    @NonNull
    @Override
    public String toString() {
        // Device identifiers and server messages stay out of logs.
        return "GmsTs43Operator{operation=" + operation + ", operationType=" + operationType + ", operationTargets="
                + operationTargets + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<GmsTs43Operator> CREATOR = findCreator(GmsTs43Operator.class);
}
