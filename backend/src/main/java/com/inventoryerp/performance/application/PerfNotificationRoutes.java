package com.inventoryerp.performance.application;

import com.inventoryerp.shared.events.DomainEvents;
import com.inventoryerp.notificationrouting.spi.Party;
import com.inventoryerp.notificationrouting.spi.RoutedEvent;
import com.inventoryerp.notificationrouting.spi.RoutedEventSource;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Who hears about performance and goals (OPS-4). "Something waits for you" and "your request was decided" come from the
 * approval engine already, for every document type.
 */
@Component
public class PerfNotificationRoutes implements RoutedEventSource {

    private static final String AREA = "performance";

    private static final String RESPONSIBLE = "SELECT r.\"userId\" FROM \"PerfScorecard\" s JOIN \"HrEmployee\" r ON r.id ="
            + " s.\"responsibleId\" WHERE s.\"organizationId\" = :org AND s.id = ";
    private static final String OF_GOAL = "(SELECT \"scorecardId\" FROM \"PerfGoal\" WHERE id = :id)";
    private static final String OF_ACTION = "(SELECT \"scorecardId\" FROM \"PerfAction\" WHERE id = :id)";

    /** Who prepares the scorecard (ORG-7). */
    static final String MANAGER = """
            SELECT m."userId" FROM "PerfScorecard" s
              LEFT JOIN "HrEmployee" e ON e.id = s."employeeId"
              LEFT JOIN "HrTeam" t ON t.id = s."teamId"
              LEFT JOIN "HrDepartment" d ON d.id = s."departmentId"
              LEFT JOIN "PerfSettings" p ON p."organizationId" = s."organizationId" AND s.level = 'company'
              JOIN "HrEmployee" m ON m.id = COALESCE(e."supervisorId", t."leaderId", d."managerId", p."generalManagerId")
             WHERE s."organizationId" = :org AND s.id =\s""";

    private static Party responsible(String scorecard) {
        return Party.query("responsible", "Responsible person", RESPONSIBLE + scorecard);
    }

    private static Party manager(String scorecard) {
        return Party.query("manager", "Manager of the scorecard", MANAGER + scorecard);
    }

    @Override
    public List<RoutedEvent> routedEvents() {
        String goal = "SELECT g.name, g.\"scorecardId\" FROM \"PerfGoal\" g JOIN \"PerfScorecard\" s ON s.id ="
                + " g.\"scorecardId\" WHERE g.id = :id AND g.\"organizationId\" = :org AND g.state = 'active' AND s.status ="
                + " 'active'";
        String card = "SELECT id FROM \"PerfScorecard\" WHERE id = :id AND \"organizationId\" = :org AND status = 'review'";
        String action = "SELECT title FROM \"PerfAction\" WHERE id = :id AND \"organizationId\" = :org AND status = 'open'";
        Party actionOwner = Party.employee("actionOwner", "Owner of the action", "PerfAction", "ownerId");
        return List.of(
                RoutedEvent.on(DomainEvents.PERFORMANCE_SCORECARD_DECIDED, "scorecardId")
                        .area(AREA)
                        .label("Targets or evaluation decided")
                        .record("SELECT id FROM \"PerfScorecard\" WHERE id = :id AND \"organizationId\" = :org AND"
                                + " \"approvedAt\" IS NOT NULL")
                        .party(Party.payload("responsible", "Responsible person", "responsibleUserId"))
                        .defaults("responsible")
                        .title("{document} {outcome}: {reference}")
                        .body("{comment}")
                        .href("/performance/scorecards/{id}")
                        .build(),
                RoutedEvent.on(DomainEvents.PERFORMANCE_GOAL_BEHIND, "goalId")
                        .area(AREA)
                        .label("A goal falls behind")
                        .record(goal + " AND g.progress = 'behind'")
                        .party(responsible(OF_GOAL))
                        .party(manager(OF_GOAL))
                        .defaults("responsible", "manager")
                        .title("{name} is behind: {reference}")
                        .href("/performance/scorecards/{scorecardId}")
                        .build(),
                RoutedEvent.on(DomainEvents.PERFORMANCE_ENTRY_MISSING, "goalId")
                        .area(AREA)
                        .label("A figure was not typed in for some days")
                        .record(goal)
                        .party(Party.query("typist", "Whoever types the figure", "SELECT e.\"userId\" FROM \"PerfGoal\" g JOIN"
                                + " \"PerfScorecard\" s ON s.id = g.\"scorecardId\" JOIN \"HrEmployee\" e ON e.id ="
                                + " COALESCE(g.\"kpiOwnerId\", s.\"responsibleId\") WHERE g.id = :id AND"
                                + " g.\"organizationId\" = :org"))
                        .party(manager(OF_GOAL))
                        .defaults("typist")
                        .title("Type in the figure of {name}")
                        .body("{reference}")
                        .href("/performance/me")
                        .build(),
                RoutedEvent.on(DomainEvents.PERFORMANCE_EVALUATION_DUE, "scorecardId")
                        .area(AREA)
                        .label("Evaluation due")
                        .record(card)
                        .party(manager(":id"))
                        .party(responsible(":id"))
                        .defaults("manager")
                        .title("Evaluation due: {reference}")
                        .body("The period has ended. Explain the results and submit the evaluation.")
                        .href("/performance/scorecards/{id}")
                        .build(),
                RoutedEvent.on(DomainEvents.PERFORMANCE_EVALUATION_OVERDUE, "scorecardId")
                        .area(AREA)
                        .label("Evaluation still missing")
                        .record(card)
                        .party(manager(":id"))
                        .party(Party.payload("approver", "Approver", "approverIds"))
                        .defaults("manager", "approver")
                        .title("Evaluation still missing: {reference}")
                        .href("/performance/scorecards/{id}")
                        .build(),
                RoutedEvent.on(DomainEvents.PERFORMANCE_ACTION_DUE, "actionId")
                        .area(AREA)
                        .label("Corrective action due soon")
                        .record(action)
                        .party(actionOwner)
                        .party(manager(OF_ACTION))
                        .defaults("actionOwner", "manager")
                        .title("Action due on {dueDate}: {title}")
                        .href("/performance/actions")
                        .build(),
                RoutedEvent.on(DomainEvents.PERFORMANCE_ACTION_OVERDUE, "actionId")
                        .area(AREA)
                        .label("Corrective action overdue")
                        .record(action)
                        .party(actionOwner)
                        .party(manager(OF_ACTION))
                        .defaults("actionOwner", "manager")
                        .title("Action overdue since {dueDate}: {title}")
                        .href("/performance/actions")
                        .build());
    }
}
