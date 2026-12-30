package dev.sophi.cli

import com.github.ajalt.clikt.core.subcommands
import kotlin.system.exitProcess

// ArcadeDB (or the GraalVM polyglot engine it initializes for memory-enabled commands) spins up
// non-daemon background threads that are never explicitly torn down by any single subcommand —
// MemoryCommand.kt's palace() in particular is opened and never closed. Rather than chase down
// and .close() every call site individually, force the JVM to exit once Clikt's own dispatch
// returns normally: this is the one place every subcommand routes through. ScheduleDaemonCommand's
// `while (true)` loop never returns on its own, so this line is only reached there via its
// shutdown-hook-driven signal exit, which is already tearing the process down anyway.
fun main(args: Array<String>) {
    // document_look draws pages with Java2D: no window, no Dock icon, no display needed on a Linux server.
    if (System.getProperty("java.awt.headless") == null) System.setProperty("java.awt.headless", "true")
    SophiCli()
        .subcommands(
            McpServeCommand(),
            UpdateCommand(),
            ServeCommand(),
            McpCommand().subcommands(McpLoginCommand(), McpLogoutCommand()),
            PlansCommand(),
            RunCommand(),
            RunbooksCommand(),
            FlowCommand(),
            SecretCommand().subcommands(SecretSetCommand(), SecretListCommand(), SecretRemoveCommand()),
            MemoryCommand(),
            HooksCommand().subcommands(HooksListCommand(), HooksTrustCommand()),
            LessonsCommand().subcommands(LessonsListCommand(), LessonsArchiveCommand(), LessonsForgetCommand()),
            FeedbackCommand().subcommands(FeedbackListCommand(), FeedbackDeleteCommand()),
            ContextCommand().subcommands(ContextAddCommand(), ContextListCommand(), ContextRemoveCommand(), ContextGlobalCommand(), ContextResetCommand(), ContextEvalCommand()),
            KbCommand().subcommands(KbAddCommand(), KbListCommand(), KbRemoveCommand(), KbSearchCommand()),
            ExportCommand(),
            ModelsCommand().subcommands(ModelsInspectCommand()),
            System1Command().subcommands(System1RenderCommand(), System1ParseCommand()),
            ScheduleCommand().subcommands(
                ScheduleRunDueCommand(), ScheduleDaemonCommand(),
                ScheduleListCommand(), ScheduleLogCommand(), ScheduleRunCommand(), ScheduleTestCommand(),
                SchedulePauseCommand(), ScheduleResumeCommand(), ScheduleRemoveCommand(),
                ScheduleInstallLaunchdCommand(), ScheduleInstallCronCommand(), ScheduleProfileCommand(), ScheduleWebhookUrlCommand()
            ),
            ProposalsCommand().subcommands(
                ProposalsListCommand(), ProposalsAcceptCommand(), ProposalsRejectCommand(),
                ProposalImplementCommand(), ProposalCleanupCommand()
            ),
            GoalCommand().subcommands(GoalRunCommand()),
            skillsCommand(),
            legacySkillCommand(),
            PluginInstallCommand(),
            PluginsCommand().subcommands(PluginsListCommand(), PluginsRemoveCommand()),
            VersionsCommand().subcommands(VersionsListCommand(), VersionsShowCommand(), VersionsRevertCommand()),
            ArtifactsCommand().subcommands(ArtifactsListCommand(), ArtifactsOpenCommand(), ArtifactsUndoCommand(), ArtifactsRemoveCommand(), ArtifactsBuildCommand(), ArtifactsExportCommand()),
            EvalsCommand().subcommands(EvalsRunCommand()),
            TournamentCommand().subcommands(TournamentRunCommand(), TournamentPromoteCommand(), TournamentStatusCommand()),
            ConfigCommand().subcommands(ConfigActivateCommand(), ConfigSeedCommand()),
            SetupCommand().subcommands(SetupLocalCommand(), SetupAddCommand(), SetupListCommand(), SetupRemoveCommand(), SetupDefaultCommand()),
            ProfileCommand().subcommands(ProfileListCommand(), ProfileShowCommand(), ProfileCreateCommand(), ProfileEditCommand(), ProfileRemoveCommand()),
            DoctorCommand(),
            ResumeCommand(),
            BriefingCommand(),
            ReportsCommand(),
            DayCommand(),
            UsageCommand()
        )
        .main(args)
    exitProcess(0)
}
