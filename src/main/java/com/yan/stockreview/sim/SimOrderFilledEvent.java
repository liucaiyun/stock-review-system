package com.yan.stockreview.sim;

/**
 * 一笔模拟成交已落库。
 *
 * <p>存在的理由：成交通知原来是「每 N 分钟轮询一次」，手动下单后要等下一个轮询窗口
 * 才收到邮件，看起来像 SMTP 延迟。改成成交后发事件，邮件任务收到就安排一次立即检查，
 * 定时轮询只作为兜底（进程重启、事件丢失的情况）。
 *
 * <p>只带 accountId，不带订单详情：邮件任务自己按账户去查当天成交，
 * 这样同一轮多笔成交能被合并成一封，不会一笔一封。
 */
public record SimOrderFilledEvent(Long accountId) {}
