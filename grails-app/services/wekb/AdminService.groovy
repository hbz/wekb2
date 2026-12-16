package wekb

import grails.gorm.transactions.Transactional
import grails.plugin.springsecurity.SpringSecurityService
import wekb.helper.RDStore
import wekb.tools.FileCheck
import wekb.tools.FtpConnectToolKit
import wekb.tools.HttpConnectToolkit

import java.util.concurrent.ExecutorService

@Transactional
class AdminService {

    def sessionRegistry
    AutoUpdatePackagesService autoUpdatePackagesService
    SpringSecurityService springSecurityService
    ExportService exportService
    ExecutorService executorService

    int setKbartFileHashs(Date lastRun) {
        int kbartFileHashs = 0
        KbartSource.findAllByAutomaticUpdates(true).each { KbartSource kbartSource ->
            if(kbartSource.lastRun > lastRun) {
                if (kbartSource && (kbartSource.lastUpdateUrl || kbartSource.url)) {
                    if ((HttpConnectToolkit.containsDateStamp(kbartSource.url)) && kbartSource.lastUpdateUrl) {
                        File file = exportService.kbartFromUrl(kbartSource.lastUpdateUrl, kbartSource.urlToken)
                        if (file) {
                            String newHash = FileCheck.computeHash(file)
                            kbartSource.kbartFileHash = newHash
                            kbartSource.save()
                            kbartFileHashs++
                        }
                    } else {
                        File file = exportService.kbartFromUrl(kbartSource.url, kbartSource.urlToken)
                        if (file) {
                            String newHash = FileCheck.computeHash(file)
                            kbartSource.kbartFileHash = newHash
                            kbartSource.save()
                            kbartFileHashs++
                        }
                    }

                } else if (kbartSource.ftpServerUrl) {
                    File file = FtpConnectToolKit.ftpConnectAndGetFile(kbartSource.ftpServerUrl, kbartSource.ftpDirectory, kbartSource.ftpFileName, kbartSource.ftpUsername, kbartSource.ftpPassword)
                    if (file) {
                        String newHash = FileCheck.computeHash(file)
                        kbartSource.kbartFileHash = newHash
                        kbartSource.save()
                        kbartFileHashs++
                    }
                }
            }
        }
        return kbartFileHashs

    }


    int getNumberOfActiveUsers() {
        getActiveUsers( (1000 * 60 * 10) ).size() // 10 minutes
    }

    List getActiveUsers(long ms) {
        List result = []

        sessionRegistry.getAllPrincipals().each { user ->
            List lastAccessTimes = []

            sessionRegistry.getAllSessions(user, false).each { userSession ->
                if (user.username == springSecurityService.getCurrentUser()?.username) {
                    userSession.refreshLastRequest()
                }
                lastAccessTimes << userSession.getLastRequest().getTime()
            }
            if (lastAccessTimes.max() > System.currentTimeMillis() - ms) {
                result.add(user)
            }
        }
        result
    }


    int removeTippDuplicatesByTitleIDOfPkg(Package aPackage){
        List<TitleInstancePackagePlatform> tippsDuplicatesByTitleID = aPackage.findTippDuplicatesByTitleIDWithOutRemoved()

        int countRemoved = 0
        tippsDuplicatesByTitleID.eachWithIndex{ TitleInstancePackagePlatform sourceTipp, int i ->
            if(sourceTipp.status == RDStore.KBC_STATUS_CURRENT) {
                List tipps
                if (sourceTipp.getTippDuplicatesByTitleIDWithOutRemovedCount() > 0) {
                    tipps = sourceTipp.findTippDuplicatesByTitleIDWithoutRemoved()
                }

                tipps.each { TitleInstancePackagePlatform targetTipp ->
                    if (targetTipp.status != RDStore.KBC_STATUS_CURRENT && targetTipp.status != RDStore.KBC_STATUS_REMOVED) {
                        targetTipp.status = RDStore.KBC_STATUS_REMOVED
                        targetTipp.save()
                        countRemoved++
                    }
                }

            }
        }

        if(countRemoved > 0){
            aPackage.lastUpdated = new Date()
            aPackage.save()
        }

        return countRemoved

    }

    int removeTippDuplicatesByUrlOfPkg(Package aPackage){

        List<TitleInstancePackagePlatform> tippsDuplicatesByUrl = aPackage.findTippDuplicatesByURL()

        int countRemoved = 0
        tippsDuplicatesByUrl.each {TitleInstancePackagePlatform sourceTipp, int i ->
            if(sourceTipp.status == RDStore.KBC_STATUS_CURRENT) {
                List tipps
                if (sourceTipp.getTippDuplicatesByURLCount() > 0) {
                    tipps = sourceTipp.findTippDuplicatesByURL()
                }

                tipps.each { TitleInstancePackagePlatform targetTipp ->
                    if (targetTipp.status != RDStore.KBC_STATUS_CURRENT && targetTipp.status != RDStore.KBC_STATUS_REMOVED) {
                        targetTipp.status = RDStore.KBC_STATUS_REMOVED
                        targetTipp.save()
                        countRemoved++
                    }
                }

            }

        }

        if(countRemoved > 0){
            aPackage.lastUpdated = new Date()
            aPackage.save()
        }

        return countRemoved

    }

    int deleteTippsWithoutTitleIDByPkg(Package aPackage){

        List<TitleInstancePackagePlatform> tippsByWithoutTitleID = aPackage.findTippByWithoutTitleID()

        int count = 0

        tippsByWithoutTitleID.eachWithIndex { TitleInstancePackagePlatform titleInstancePackagePlatform, int i ->
            titleInstancePackagePlatform.status = RDStore.KBC_STATUS_REMOVED
            titleInstancePackagePlatform.save()
            count++
        }

        return count
    }


    Map updateListOfPackageWithKbart(List<Package> packageList){
        Map result = [:]

        Set<Thread> threadSetMain = Thread.getAllStackTraces().keySet()
        Thread[] threadArrayMain = threadSetMain.toArray(new Thread[threadSetMain.size()])
        boolean processRunningMain = false
        threadArrayMain.each { Thread thread ->
            if (thread.name == 'aUPAdmin') {
                processRunningMain = true
            }
        }

        if (processRunningMain) {
            result.error = "The package update for ${packageList.size()} Package is already running. Please wait this has finished."
        } else {
            executorService.execute({
                Thread.currentThread().setName('aUPAdmin')

                packageList.each { aPackage ->
                    Package aPackage1 = Package.get(aPackage.id)

                    try {
                        autoUpdatePackagesService.startAutoPackageUpdate(aPackage1)
                    }catch (Exception exception) {
                        log.error("Error by updateListOfPackageWithKbart (${aPackage1.id} -> ${aPackage1.name}): ${exception.message}")
                        //exception.printStackTrace()
                    }

                }
            })

            result.message = "The package update for ${packageList.size()} Package was started. This runs in the background."
        }

        result

    }
}
