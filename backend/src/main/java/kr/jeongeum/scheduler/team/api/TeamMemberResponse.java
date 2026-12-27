package kr.jeongeum.scheduler.team.api;

public record TeamMemberResponse(String rosterEntryId, String name, String userId, String role, boolean withdrawn) {
    public TeamMemberResponse {
        if (withdrawn) {
            name = "탈퇴 회원";
            userId = null;
            role = "MEMBER";
        }
    }
}
