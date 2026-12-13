package com.main.controller;
import com.main.entity.enums.ResponseCodeEnum;
import com.main.entity.vo.ResponseVO;
import com.main.exception.BusinessException;


import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.validation.BindException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.NoHandlerFoundException;

import jakarta.servlet.http.HttpServletRequest;

@RestControllerAdvice
public class AGlobalExceptionHandlerController extends ABaseController {

    private static final Logger logger = LoggerFactory.getLogger(AGlobalExceptionHandlerController.class);

    @ExceptionHandler(value = Exception.class)
    Object handleException(Exception e, HttpServletRequest request) {
        // 客户端提前断开（前端超时/用户关闭页面）：响应无人接收属常态事件，WARN 一行带过不打堆栈
        if (isClientAbort(e)) {
            logger.warn("客户端连接已中断，放弃写入响应: {} {}", request.getMethod(), request.getRequestURL());
            return null;
        }
        // 业务异常是客户端错误（任务不存在/参数不对/配额不足等），非服务器故障，一行 WARN 即可；
        // 其余未知异常保留 ERROR + 完整堆栈供排障
        if (e instanceof BusinessException) {
            logger.warn("业务异常 {} {}: {}", request.getMethod(), request.getRequestURL(), e.getMessage());
        } else {
            logger.error("请求错误，请求地址{},错误信息:", request.getRequestURL(), e);
        }
        ResponseVO ajaxResponse = new ResponseVO();
        //404
        if (e instanceof NoHandlerFoundException) {
            ajaxResponse.setCode(ResponseCodeEnum.CODE_404.getCode());
            ajaxResponse.setInfo(ResponseCodeEnum.CODE_404.getMsg());
            ajaxResponse.setStatus(STATUC_ERROR);
        } else if (e instanceof BusinessException) {
            //业务错误
            BusinessException biz = (BusinessException) e;
            ajaxResponse.setCode(biz.getCode() == null ? ResponseCodeEnum.CODE_600.getCode() : biz.getCode());
            ajaxResponse.setInfo(biz.getMessage());
            ajaxResponse.setStatus(STATUC_ERROR);
        } else if (e instanceof BindException|| e instanceof MethodArgumentTypeMismatchException) {
            //参数类型错误
            ajaxResponse.setCode(ResponseCodeEnum.CODE_600.getCode());
            ajaxResponse.setInfo(ResponseCodeEnum.CODE_600.getMsg());
            ajaxResponse.setStatus(STATUC_ERROR);
        } else if (e instanceof DuplicateKeyException) {
            //主键冲突
            ajaxResponse.setCode(ResponseCodeEnum.CODE_601.getCode());
            ajaxResponse.setInfo(ResponseCodeEnum.CODE_601.getMsg());
            ajaxResponse.setStatus(STATUC_ERROR);
        } else {
            ajaxResponse.setCode(ResponseCodeEnum.CODE_500.getCode());
            ajaxResponse.setInfo(ResponseCodeEnum.CODE_500.getMsg());
            ajaxResponse.setStatus(STATUC_ERROR);
        }
        return ajaxResponse;
    }

    /** 客户端中止识别：异步写响应失败 / Tomcat 连接中止，沿 cause 链向上查 */
    private boolean isClientAbort(Throwable e) {
        while (e != null) {
            if (e instanceof org.springframework.web.context.request.async.AsyncRequestNotUsableException
                    || e instanceof org.apache.catalina.connector.ClientAbortException) {
                return true;
            }
            e = e.getCause();
        }
        return false;
    }
}
