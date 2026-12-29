//! Native events are id-less. The scheduler owns plan cooldowns and device policy.
use crate::{App, Command, SidecarManager, State};
use grimoire_core::ChapterAlert;
use std::{
    cell::Cell,
    collections::HashSet,
    rc::Rc,
    sync::Arc,
    time::{Duration, Instant},
};

fn active(last: &Cell<Option<Instant>>, now: Instant) -> bool {
    if last
        .get()
        .is_some_and(|at| now.duration_since(at) < Duration::from_secs(30))
    {
        return false;
    }
    last.set(Some(now));
    true
}

fn gained_focus(previous: &mut bool, focused: bool) -> bool {
    let gained = focused && !*previous;
    *previous = focused;
    gained
}

pub fn observe(app: App<State>) -> App<State> {
    let ui = app.handle();
    let last = Rc::new(Cell::new(None));
    let input = move || {
        let last = last.clone();
        let ui = ui.clone();
        move || {
            if active(&last, Instant::now()) {
                ui.update(|s, _| {
                    if let Some(rpc) = s.rpc() {
                        let _ = rpc.notify("userActive");
                    }
                });
            }
        }
    };
    let key = input();
    let pointer = input();
    let ui = app.handle();
    app.on_window_key(move |_| key())
        .on_window_pointer(move |_| pointer())
        .on_window_focus(move |e| {
            let focused = e.focused();
            ui.update(move |s, _| {
                if gained_focus(&mut s.focused, focused)
                    && let Some(rpc) = s.rpc()
                {
                    let _ = rpc.notify("windowFocused");
                }
            });
        })
}

pub fn watch(runtime: &tokio::runtime::Runtime, manager: &Arc<SidecarManager>) {
    let weak = Arc::downgrade(manager);
    grimoire_platform::desktop::watch_power(move |sleeping| {
        if let Some(manager) = weak.upgrade()
            && let Ok(rpc) = manager.rpc()
        {
            let _ = rpc.notify(if sleeping {
                "systemSleeping"
            } else {
                "systemResumed"
            });
        }
    });
    let weak = Arc::downgrade(manager);
    runtime.spawn(async move {
        let mut online = true;
        loop {
            // A local route lookup only. UDP connect sends no packet.
            let route = std::net::UdpSocket::bind("0.0.0.0:0")
                .and_then(|s| s.connect("192.0.2.1:9"))
                .is_ok()
                || std::net::UdpSocket::bind("[::]:0")
                    .and_then(|s| s.connect("[2001:db8::1]:9"))
                    .is_ok();
            if !online
                && route
                && let Some(manager) = weak.upgrade()
                && let Ok(rpc) = manager.rpc()
            {
                let _ = rpc.notify("networkReturned");
            }
            online = route;
            tokio::time::sleep(Duration::from_secs(10)).await;
        }
    });
}

#[derive(Default)]
pub(super) struct Alerts(HashSet<i64>);
impl Alerts {
    fn fresh<'a>(&mut self, alerts: &'a [ChapterAlert]) -> Vec<&'a ChapterAlert> {
        self.0.retain(|id| alerts.iter().any(|a| a.id == *id));
        alerts.iter().filter(|a| self.0.insert(a.id)).collect()
    }
}
fn deliver(
    messages: Vec<(String, String)>,
    ids: Vec<i64>,
    post: impl Fn(&str, &str) -> bool,
) -> Command {
    for (title, body) in messages {
        // Permission or OS delivery failures still leave the entries in Updates.
        let _ = post(&title, &body);
    }
    Command::AckChapterAlerts { ids }
}
impl State {
    pub(super) fn deliver_alerts(&mut self, alerts: &[ChapterAlert]) {
        if self.engine.is_none() {
            return;
        }
        let fresh = self.alerts.fresh(alerts);
        if fresh.is_empty() {
            return;
        }
        let ids = fresh.iter().map(|a| a.id).collect();
        let messages = if fresh.len() > 3 {
            let names = fresh
                .iter()
                .take(3)
                .map(|a| a.title.as_str())
                .collect::<Vec<_>>()
                .join(", ");
            vec![(
                self.i18n.t("alerts.title"),
                format!("{names} +{}", fresh.len() - 3),
            )]
        } else {
            fresh
                .iter()
                .map(|a| {
                    let mut lines = Vec::new();
                    if a.readable > 0 {
                        lines.push(
                            self.i18n
                                .t_args("tasks.newChapters", &[("count", &a.readable.to_string())]),
                        );
                    }
                    if a.locked > 0 {
                        lines.push(format!("{} {}", a.locked, self.i18n.t("updates.locked")));
                    }
                    (a.title.clone(), lines.join(", "))
                })
                .collect()
        };
        self.background(
            async move {
                tokio::task::spawn_blocking(move || {
                    deliver(messages, ids, grimoire_platform::desktop::notify)
                })
                .await
            },
            |s, result| {
                if let Ok(cmd) = result {
                    s.send(cmd)
                }
            },
        );
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn account_return_rechecks_once_per_focus_gain_without_a_book() {
        let mut focused = true;
        assert!(!gained_focus(&mut focused, true));
        assert!(!gained_focus(&mut focused, false));
        assert!(gained_focus(&mut focused, true));
        assert!(!gained_focus(&mut focused, true));
    }

    #[test]
    fn activity_throttles_bursts_and_resumes_after_idle() {
        let t = Instant::now();
        let last = Cell::new(None);
        assert!(active(&last, t));
        assert!(!active(&last, t));
        assert!(active(&last, t + Duration::from_secs(31)));
    }
    #[test]
    fn denied_locked_and_repeated_alerts_ack_once() {
        let mut seen = Alerts::default();
        let alerts = [
            ChapterAlert {
                id: 3,
                locked: 2,
                ..Default::default()
            },
            ChapterAlert {
                id: 4,
                readable: 1,
                ..Default::default()
            },
        ];
        let ids = seen.fresh(&alerts).iter().map(|a| a.id).collect();
        assert!(seen.fresh(&alerts).is_empty());
        let Command::AckChapterAlerts { ids } =
            deliver(vec![Default::default(); 2], ids, |_, _| false)
        else {
            panic!()
        };
        assert_eq!(ids, [3, 4]);
    }
}
