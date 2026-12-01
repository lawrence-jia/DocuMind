import { BrandMark } from "@/components/common/BrandMark";

export function WelcomeScreen() {
  return (
    <div className="mx-auto w-full max-w-[800px] px-4 pt-8 pb-4 sm:px-6">
      <BrandMark className="mb-6 h-14 w-14 sm:h-16 sm:w-16" />
      <h1 className="font-display text-[34px] leading-[1.4] tracking-tight sm:text-[44px]">
        从知识中，找到答案。
      </h1>
      <p className="mt-3 text-sm leading-7 text-muted-foreground sm:text-[15px]">
        一个好问题，是新发现的开始。让我们一起连接知识与想法。
      </p>
    </div>
  );
}
