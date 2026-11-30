package com.documind.console.audit.service;

import com.documind.foundation.exceptions.ClientException;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/** Bounded RFC4180 output; neutralize spreadsheet formulas in operator-controlled cells. */
public final class AuditCsv {
    private final ByteArrayOutputStream output=new ByteArrayOutputStream();
    private static final int MAX_BYTES=32*1024*1024;
    public AuditCsv() {output.writeBytes(new byte[]{(byte)0xef,(byte)0xbb,(byte)0xbf});}
    public void row(Object... values) {
        StringBuilder row=new StringBuilder();
        for(int i=0;i<values.length;i++) {
            if(i>0) row.append(',');
            String value=values[i]==null?"":String.valueOf(values[i]);
            String first=value.stripLeading();
            if(!first.isEmpty() && "=+-@".indexOf(first.charAt(0))>=0) value="'"+value;
            row.append('"').append(value.replace("\"","\"\"")).append('"');
        }
        row.append("\r\n");byte[] bytes=row.toString().getBytes(StandardCharsets.UTF_8);
        if(output.size()+bytes.length>MAX_BYTES) throw new ClientException("导出超过 32 MiB，请缩小筛选范围");
        output.writeBytes(bytes);
    }
    public byte[] bytes() {return output.toByteArray();}
}
