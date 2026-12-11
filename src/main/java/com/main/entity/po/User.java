package com.main.entity.po;

import lombok.Data;

import java.io.Serializable;
import java.time.LocalDateTime;

@Data
public class User implements Serializable {
    private static final long serialVersionUID = 1L;

    private Long id;

    /** 邮箱账号（新注册用户）；与 phone 互斥，其一为 null */
    private String email;

    /** 手机号账号（存量用户）；与 email 互斥，其一为 null */
    private String phone;

    private String nickname;
    private String passwordHash;
    private String avatar;

    /** 档位预留：free/pro/…，后续付费扩容只改此值 */
    private String plan;

    private boolean admin;

    /** 个性化额度预留（MB），非空优先于档位额度 */
    private Long customQuotaMb;

    /** 加用量（MB）：在基础额度之上累加，用于运营/付费加量 */
    private Long extraQuotaMb;

    private LocalDateTime createdAt;

    /** 账号标识：邮箱优先，其次手机号（visitors/parse_history 绑定、日志展示用） */
    public String accountKey() {
        return email != null ? email : phone;
    }
}
