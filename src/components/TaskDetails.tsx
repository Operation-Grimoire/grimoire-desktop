import { useI18n } from "../i18n";
import { taskDetails, type TaskDetail, type TaskResult } from "../utils/taskLog";

const TONE: Record<NonNullable<TaskDetail["tone"]>, string> = {
  accent: "text-accent",
  warning: "text-warn",
  error: "text-destructive",
};

/** What a finished run did, as short phrases set apart by space. */
export function TaskDetails({ status, counts }: TaskResult) {
  const { t } = useI18n();
  return (
    <span className="flex flex-wrap gap-x-3 gap-y-0.5 tabular-nums">
      {taskDetails({ status, counts }, t).map(({ text, tone }) => (
        <span key={text} className={tone && TONE[tone]}>{text}</span>
      ))}
    </span>
  );
}
