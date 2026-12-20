package kr.jeongeum.scheduler.roster.api;

import java.util.List;

public record RosterEntryResponse(String id, String name, String userId, String loginId,
        String displayName, String accountStatus, long version, String signupGlobalRole, List<LeaderTeam> leaderTeams) {
    public RosterEntryResponse {
        if ("WITHDRAWN".equals(accountStatus)) {
            name = displayName = "탈퇴 회원";
            loginId = null;
            signupGlobalRole = "MEMBER";
            leaderTeams = List.of();
        }
        leaderTeams = List.copyOf(leaderTeams);
    }

    public record LeaderTeam(String id, String name, String kind) {}
}
