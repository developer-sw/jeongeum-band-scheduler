"use client";

import { useEffect, useRef, useState } from "react";
import { primaryButton, secondaryButton } from "@/components/auth-ui";
import { ApiError } from "@/lib/api/client";
import { proofLifetime, type ConfirmationOffer } from "./confirmation";

type Step = "offer" | "waiting" | "received" | "saving" | "recovery" | "checking";
const recoveryWarning = "서버에 이미 연결되어 알림이 발송될 수 있어요. 이 기기 연결을 복구하거나 기기 목록에서 확인해 주세요.";
const held = "새 기기 연결만 보류했어요. 내 알림함과 기존 기기는 그대로 이용할 수 있어요.";

export function ConfirmationPanel({ offer, onFinish }: { offer: ConfirmationOffer; onFinish: (message: string) => void }) {
  const attempt = useRef<ReturnType<ConfirmationOffer> | null>(null);
  const [step, setStep] = useState<Step>("offer");
  const [notice, setNotice] = useState("");
  const [seconds, setSeconds] = useState(120);
  const deadline = useRef(0);

  function reset(message: string) {
    attempt.current?.cancel();
    attempt.current = null;
    setStep("offer");
    setNotice(message);
  }
  useEffect(() => () => {
    attempt.current?.cancel();
    attempt.current = null;
  }, []);
  useEffect(() => {
    if (step !== "waiting" && step !== "received") return;
    const leave = () => reset("설정 화면을 벗어나 확인을 중단했어요. " + held);
    const visible = () => { if (document.visibilityState !== "visible") leave(); };
    document.addEventListener("visibilitychange", visible);
    window.addEventListener("pagehide", leave);
    const timer = setInterval(() => {
      const remaining = Math.ceil((deadline.current - performance.now()) / 1000);
      if (remaining <= 0) reset("확인 시간이 지났어요. " + held);
      else setSeconds(remaining);
    }, 500);
    return () => {
      clearInterval(timer);
      document.removeEventListener("visibilitychange", visible);
      window.removeEventListener("pagehide", leave);
    };
  }, [step]);

  async function request() {
    if (attempt.current) return;
    const active = offer();
    attempt.current = active;
    deadline.current = performance.now() + proofLifetime;
    setStep("waiting");
    setSeconds(120);
    setNotice("");
    try {
      await active.receive();
      if (active === attempt.current) setStep("received");
    } catch (error) {
      if (active !== attempt.current) return;
      reset(error instanceof ApiError && error.status === 429
        ? "요청 횟수가 많아요. 1분 이상 기다린 뒤 다시 시도해 주세요."
        : "수신을 확인하지 못했어요. 다른 창에서 확인 중인지 살펴보세요. " + held);
    }
  }
  async function finish(recover: boolean) {
    const active = attempt.current;
    if (!active) return;
    setStep(recover ? "checking" : "saving");
    setNotice("");
    try {
      if (recover) await active.recover();
      else await active.confirm();
      if (active === attempt.current) onFinish("이 기기의 알림 연결을 확인했어요. 실제 도착은 기기와 네트워크 상태에 따라 달라질 수 있어요.");
    } catch (error) {
      if (active !== attempt.current) return;
      if (recover || error instanceof ApiError && error.code === "PROOF_RECOVERY") {
        setStep("recovery");
        if (recover) setNotice("복구하지 못했어요. 새로 등록하지 않고 기존 연결만 확인해요.");
      } else if (error instanceof ApiError && error.code === "PROOF_NOT_SENT") {
        setNotice("연결 확정 요청을 보내지 못했어요. 연결 상태를 확인한 뒤 남은 시간 안에 다시 확정해 주세요.");
        setStep("received");
      } else if (error instanceof ApiError && error.code === "PROOF_STORAGE") {
        setNotice("기기에 연결 정보를 저장하지 못했어요. 아직 등록되지 않았어요. 시간 안에 다시 확정할 수 있어요.");
        setStep("received");
      } else reset(held);
    }
  }

  return <section className="mt-4 rounded-xl bg-paper p-4 text-sm leading-7" aria-label="새 기기 연결 확인">
    <h3 className="font-bold">새 기기 연결 확인</h3>
    <div role="status">
      {step === "offer" && <p>확인 알림에는 회원·예약 정보가 없지만 공유 기기나 잠금 화면에 앱 이름과 도착 시각이 보일 수 있어요. 본인 기기에서만 요청해 주세요. 이 화면을 열어 둔 채 2분 안에 연결을 확정해야 해요.</p>}
      {step === "waiting" && <p>확인 알림을 기다리고 있어요. 이 화면을 열어 두세요.</p>}
      {step === "received" && <p>확인 알림을 받았어요. 지금 로그인한 계정에 이 기기를 연결할까요?</p>}
      {step === "saving" && <p>이 기기의 연결을 확인하고 있어요.</p>}
      {step === "recovery" && <p>{recoveryWarning}</p>}
      {step === "checking" && <p>기존 연결을 다시 확인하고 있어요.</p>}
      {notice && <p>{notice}</p>}
    </div>
    {(step === "waiting" || step === "received") && <p role="timer">남은 확인 시간 {seconds}초</p>}
    <div className="mt-3 flex flex-wrap gap-3">
      {step === "offer" && <>
        <button type="button" className={primaryButton} onClick={() => void request()}>확인 알림 1건 받기</button>
        <button type="button" className={secondaryButton} onClick={() => onFinish(held)}>나중에</button>
      </>}
      {step === "received" && <button type="button" className={primaryButton} onClick={() => void finish(false)}>이 기기 연결 확정</button>}
      {(step === "waiting" || step === "received") && <button type="button" className={secondaryButton} onClick={() => reset("확인을 취소했어요. 요청 후 1분이 지나면 다시 요청할 수 있어요.")}>확인 취소</button>}
      {step === "recovery" && <>
        <button type="button" className={primaryButton} onClick={() => void finish(true)}>이 기기 연결 복구</button>
        <button type="button" className={secondaryButton} onClick={() => onFinish(recoveryWarning)}>목록 확인</button>
      </>}
    </div>
  </section>;
}
