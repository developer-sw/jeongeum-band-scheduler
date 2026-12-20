package kr.jeongeum.scheduler.member.api;

public record AdminMemberResponse(String id, String loginId, String displayName, String globalRole,
        String status, String rosterEntryId, long version) {
    public AdminMemberResponse {
        if ("WITHDRAWN".equals(status)) {
            loginId = null;
            displayName = "탈퇴 회원";
            globalRole = "MEMBER";
        }
    }
}
