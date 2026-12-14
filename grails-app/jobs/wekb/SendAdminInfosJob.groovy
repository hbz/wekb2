package wekb

import grails.core.GrailsApplication
import org.elasticsearch.client.RequestOptions
import org.elasticsearch.client.RestHighLevelClient
import org.elasticsearch.client.core.CountRequest
import org.elasticsearch.client.core.CountResponse
import org.elasticsearch.client.indices.GetIndexRequest
import wekb.helper.RDStore
import wekb.system.FTControl
import wekb.utils.ServerUtils
import grails.plugins.mail.MailService

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

class SendAdminInfosJob {

    MailService mailService
    GrailsApplication grailsApplication
    def ESWrapperService

    static triggers = {
        // Cron timer.
        cron name: 'SendAdminInfos', cronExpression: "0 0 7 * * ? *" // daily at 07:00
    }

    def execute() {
        if (grailsApplication.config.getProperty('wekb.sendJobInfosJob', Boolean)) {
            log.info("Beginning scheduled send job infos job.")
            sendPackageUpdateInfos()
            sendTitleDublicatesInfos()
            //sendEsIndexCheck()
            log.info("send job infos job completed.")
        } else {
            log.info("automatic send job infos Job is not enabled - set config.wekb.sendJobInfosJob = true");
        }
    }

    private sendPackageUpdateInfos() {
        log.info("sendPackageUpdateInfos: Begin")

        if (grailsApplication.config.getProperty('grails.mail.disabled', Boolean)) {
            log.warn 'surveyService.emailToSurveyParticipationByFinish() failed due grails.mail.disabled = true'

        }else {

            String currentServer = ServerUtils.getCurrentServer()
            String subjectSystemPraefix = currentServer == ServerUtils.SERVER_PROD ? "" : "${ServerUtils.getCurrentServerSystemId()} - "
            String mailSubject = subjectSystemPraefix + "we:kb Manage Package Update Jobs"

            Date yesterday = Date.from(Instant.now().minus(1, ChronoUnit.DAYS))

            List<UpdatePackageInfo> autoUpdates = UpdatePackageInfo.executeQuery("""from UpdatePackageInfo upi
                                where upi.automaticUpdate = true and upi.status in (:status) and upi.dateCreated > :yesterday and upi.pkg.status = :pkgStatus
                                order by upi.dateCreated
                                """, [pkgStatus: RDStore.KBC_STATUS_CURRENT, status   : [RDStore.UPDATE_STATUS_FAILED, RDStore.UPDATE_STATUS_WARNING], yesterday: yesterday])

            autoUpdates.groupBy { it.pkg.provider }.each { provider, updates ->

                List<UpdatePackageInfo> failedUpdates = updates.findAll {it.status == RDStore.UPDATE_STATUS_FAILED}

                List<UpdatePackageInfo> warningUpdates = updates.findAll {it.status == RDStore.UPDATE_STATUS_WARNING}

                String newMailSubject = "${mailSubject} (${provider.name}): " + "${failedUpdates.size()} Failed, " + "${warningUpdates.size()} Warnings"

                try {
                    mailService.sendMail {
                        to "wekb@hbz-nrw.de", "moetez.djebeniani@hbz-nrw.de"
                        from "wekb Server <wekb-managePackageUpdateJobs@wekbServer>"
                        subject newMailSubject
                        html(view: "/mailTemplate/html/packageUpdateJobsMail", model: [provider      : provider, failedUpdates : failedUpdates, warningUpdates: warningUpdates])
                    }
                } catch (Exception e) {
                    log.error("SendAdminInfosJob - sendPackageUpdateInfos() :: Unable to send email for provider ${provider.name}", e)
                }
            }
        }
        log.info("sendPackageUpdateInfos: End")
    }

    private sendTitleDublicatesInfos() {
        log.info("sendTitleDublicatesInfos: Begin")

        if (grailsApplication.config.getProperty('grails.mail.disabled', Boolean)) {
            log.warn 'sendTitleDublicatesInfos failed due grails.mail.disabled = true'

        }else {

            List<Package> pkgs = []
            Package.findAll([sort: 'name']).eachWithIndex { Package aPackage, int index ->
                Integer tippDuplicatesByTitleIDCount = aPackage.getTippDuplicatesByTitleIDWithOutRemovedCount()

                if (tippDuplicatesByTitleIDCount > 0) {
                    pkgs << [pkg: aPackage, tippDuplicatesByTitleIDCount: tippDuplicatesByTitleIDCount]
                }
            }

            String currentServer = ServerUtils.getCurrentServer()
            String subjectSystemPraefix = (currentServer == ServerUtils.SERVER_PROD) ? "" : (ServerUtils.getCurrentServerSystemId() + " - ")
            String mailSubject = subjectSystemPraefix + "we:kb Manage Title Dublicates Job"
            String currentSystemId = ServerUtils.getCurrentServerSystemId()

            if (pkgs.size() > 0) {
                try {
                    mailService.sendMail {
                        to "wekb@hbz-nrw.de", "moetez.djebeniani@hbz-nrw.de"
                        from "wekb Server <wekb-manageTitleDublicatesJob@wekbServer>"
                        subject mailSubject
                        html(view: "/mailTemplate/html/titleDublicatesJobMail", model: [totalCount: pkgs.size(), pkgs: pkgs])
                    }
                } catch (Exception e) {
                    String eMsg = e.message
                    log.error("SendAdminInfosJob - sendTitleDublicatesInfos() :: Unable to perform email due to exception ${eMsg}")
                }
            } else {
                log.info("sendTitleDublicatesInfos: no Packages with Title Dublicates!")
            }
        }
        log.info("sendTitleDublicatesInfos: End")
    }

    private sendEsIndexCheck() {
        String currentServer = ServerUtils.getCurrentServer()
        String subjectSystemPraefix = (currentServer == ServerUtils.SERVER_PROD) ? "" : (ServerUtils.getCurrentServerSystemId() + " - ")
        String mailSubject = subjectSystemPraefix + "we:kb ES Index Alert"
        String currentSystemId = ServerUtils.getCurrentServerSystemId()

        RestHighLevelClient esclient = ESWrapperService.getClient()

        boolean sendMail = false

        List indices = []
        def esIndices = ESWrapperService.es_indices
        esIndices.each { def indice ->
            Map indexInfo = [:]
            indexInfo.name = indice.value
            indexInfo.type = indice.key

            GetIndexRequest request = new GetIndexRequest(indice.value)

            if (esclient.indices().exists(request, RequestOptions.DEFAULT)) {
                CountRequest countRequest = new CountRequest(indice.value)
                CountResponse countResponse = esclient.count(countRequest, RequestOptions.DEFAULT)
                indexInfo.countIndex = countResponse ? countResponse.getCount().toInteger() : 0
            } else {
                indexInfo.countIndex = 0
            }

            String query = "select count(id) from ${ESWrapperService.typePerIndex.get(indice.value)}"
            indexInfo.countDB = FTControl.executeQuery(query)[0]

            if ((indexInfo.countDB - indexInfo.countIndex) > 100) {
                sendMail = true
            }

            indices << indexInfo
        }

        try {
            esclient.close()
        }
        catch (Exception e) {
            log.error("Problem by Close ES Client", e)
        }

        if (sendMail) {

            try {
                mailService.sendMail {
                    to "wekb@hbz-nrw.de","moetez.djebeniani@hbz-nrw.de"
                    from "wekb Server <wekb-esIndexCheckJob@wekbServer>"
                    subject mailSubject
                    html(view: "/mailTemplate/html/indexAlert", model: [indices: indices])
                }
            } catch (Exception e) {
                String eMsg = e.message
                log.error("SendAdminInfosJob - sendEsIndexCheck() :: Unable to perform email due to exception ${eMsg}")
            }
        }
    }
}
