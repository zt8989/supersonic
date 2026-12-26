package com.tencent.supersonic.headless.api.pojo.enums;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.google.gson.annotations.SerializedName;

public enum FieldType {
    primary_key,
    foreign_key,
    @SerializedName(value = "partition_time", alternate = {"data_time"})
    @JsonAlias({"data_time", "time"})
    partition_time,
    time,
    @SerializedName(value = "categorical", alternate = {"dimension"})
    @JsonAlias("dimension")
    categorical,
    measure;
}
